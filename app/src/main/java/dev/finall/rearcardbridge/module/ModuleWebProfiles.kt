package dev.finall.rearcardbridge.module

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** WebUI, login windows and native requests share a profile, never another module's cookies. */
object ModuleWebProfiles {
    private const val PROFILE_PREFIX = "module:"
    private const val PREFS = "module_web_profiles"
    private const val KEY_PENDING_DELETES = "pending_deletes"
    private const val WIPE_TIMEOUT_MILLIS = 3_000L
    private const val LOG_TAG = "ModuleWebProfiles"
    private val pendingLock = Any()

    fun supported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun requireSupported() {
        if (!supported()) throw UnsupportedOperationException("当前 Android System WebView 不支持模块独立会话，请更新 WebView。")
    }

    internal fun profileName(moduleId: String): String {
        require(ModuleManifest.isValidModuleId(moduleId)) { "模块 id 非法。" }
        return "$PROFILE_PREFIX$moduleId"
    }

    /** Main thread only; attach before configuring or navigating the new WebView. */
    fun attach(view: WebView, moduleId: String) {
        requireSupported()
        clearPendingDelete(view.context, moduleId)
        WebViewCompat.setProfile(view, profileName(moduleId))
        WebViewCompat.getProfile(view).cookieManager.apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
    }

    /** ProfileStore is UI-thread-only, but CookieManager getCookie can be used by IO workers. */
    fun cookieManager(context: Context, moduleId: String): CookieManager = runBlocking(Dispatchers.Main.immediate) {
        requireSupported()
        clearPendingDelete(context, moduleId)
        ProfileStore.getInstance().getOrCreateProfile(profileName(moduleId)).cookieManager.apply {
            setAcceptCookie(true)
        }
    }

    /** Worker-only: await each Set-Cookie before following the next redirect. */
    fun saveCookies(manager: CookieManager, url: String, values: List<String>) {
        if (values.isEmpty()) return
        runBlocking(Dispatchers.Main.immediate) {
            for (value in values) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    manager.setCookie(url, value) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
            }
        }
        manager.flush()
    }

    fun clearPendingDelete(context: Context, moduleId: String) {
        prefsQueue(context).remove(profileName(moduleId))
    }

    /**
     * Deletes the module profile immediately when unused. Chromium keeps a loaded profile's
     * AwBrowserContext alive for the rest of the process and throws on deleteProfile, so when
     * in-use we wipe all cookies/storage right away and queue directory deletion for cold start.
     */
    suspend fun remove(context: Context, moduleId: String): Boolean {
        val name = profileName(moduleId)
        val queue = prefsQueue(context)
        if (!supported()) {
            queue.remove(name)
            return true
        }
        return withContext(Dispatchers.Main.immediate) {
            removeProfile(name, androidBackend(), queue)
        }
    }

    /** Runs in Application.onCreate before any WebView or module Profile is loaded into memory. */
    fun prunePendingDeletes(context: Context) {
        val queue = prefsQueue(context)
        if (queue.read().isEmpty()) return
        if (!supported()) {
            queue.write(emptySet())
            return
        }
        runCatching {
            val installed = ModuleStore(context).list().map { profileName(it.manifest.id) }.toSet()
            pruneProfiles(androidBackend(), queue, installed)
        }.onFailure { error ->
            Log.w(LOG_TAG, "冷启动清理模块 WebView 会话失败", error)
        }
    }

    private fun androidBackend(): ProfileBackend = object : ProfileBackend {
        private val store by lazy { ProfileStore.getInstance() }

        override fun profileNames(): Collection<String> = store.allProfileNames

        override fun deleteProfile(name: String): Boolean = store.deleteProfile(name)

        override suspend fun wipeProfileData(name: String) {
            val profile = runCatching { store.getProfile(name) }.getOrNull() ?: return
            runCatching {
                withTimeoutOrNull(WIPE_TIMEOUT_MILLIS) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        profile.cookieManager.removeAllCookies {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                }
                profile.cookieManager.flush()
            }
            runCatching { profile.webStorage.deleteAllData() }
            runCatching { profile.geolocationPermissions.clearAll() }
        }
    }

    private fun prefsQueue(context: Context): PendingProfileQueue {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : PendingProfileQueue {
            override fun read(): Set<String> = synchronized(pendingLock) {
                prefs.getStringSet(KEY_PENDING_DELETES, emptySet())?.toSet().orEmpty()
            }

            override fun write(names: Set<String>) {
                synchronized(pendingLock) {
                    prefs.edit().apply {
                        if (names.isEmpty()) remove(KEY_PENDING_DELETES)
                        else putStringSet(KEY_PENDING_DELETES, LinkedHashSet(names))
                    }.commit()
                }
            }

            override fun add(name: String) {
                synchronized(pendingLock) {
                    val next = LinkedHashSet(prefs.getStringSet(KEY_PENDING_DELETES, emptySet()).orEmpty())
                    if (next.add(name)) {
                        prefs.edit().putStringSet(KEY_PENDING_DELETES, next).commit()
                    }
                }
            }

            override fun remove(name: String) {
                synchronized(pendingLock) {
                    val current = prefs.getStringSet(KEY_PENDING_DELETES, emptySet()).orEmpty()
                    if (name !in current) return@synchronized
                    val next = LinkedHashSet(current)
                    next.remove(name)
                    prefs.edit().apply {
                        if (next.isEmpty()) remove(KEY_PENDING_DELETES)
                        else putStringSet(KEY_PENDING_DELETES, next)
                    }.commit()
                }
            }
        }
    }
}

internal interface ProfileBackend {
    fun profileNames(): Collection<String>
    fun deleteProfile(name: String): Boolean
    suspend fun wipeProfileData(name: String)
}

internal interface PendingProfileQueue {
    fun read(): Set<String>
    fun write(names: Set<String>)
    fun add(name: String)
    fun remove(name: String)
}

internal suspend fun removeProfile(
    name: String,
    backend: ProfileBackend,
    queue: PendingProfileQueue,
): Boolean {
    if (name !in backend.profileNames()) {
        queue.remove(name)
        return true
    }
    val deleted = try {
        backend.deleteProfile(name)
    } catch (_: IllegalStateException) {
        false
    }
    if (deleted) {
        queue.remove(name)
        return true
    }
    backend.wipeProfileData(name)
    queue.add(name)
    return false
}

internal fun pruneProfiles(
    backend: ProfileBackend,
    queue: PendingProfileQueue,
    installedProfileNames: Set<String>,
) {
    val pending = queue.read()
    if (pending.isEmpty()) return
    val existing = backend.profileNames().toSet()
    val remaining = LinkedHashSet<String>()
    for (name in pending) {
        if (name in installedProfileNames || name !in existing) continue
        val deleted = try {
            backend.deleteProfile(name)
        } catch (_: IllegalStateException) {
            false
        }
        if (!deleted) {
            remaining.add(name)
        }
    }
    queue.write(remaining)
}
