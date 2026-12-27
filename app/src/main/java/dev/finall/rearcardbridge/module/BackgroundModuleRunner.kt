package dev.finall.rearcardbridge.module

import android.content.Context
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.finall.rearcardbridge.live.ContentOperations
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** Outcome metadata for one background refresh invocation. */
data class BackgroundRunResult(
    val didSync: Boolean = false,
)

/**
 * Executes one background refresh task of a module in a shared, process-wide headless WebView.
 *
 * Reusing a single neutral WebView avoids two Chromium Android WebView pitfalls in background jobs:
 * 1. Repeatedly transitioning live WebView count 0 -> 1 -> 0 triggers Chromium's
 *    `AwNetworkChangeNotifierRegistrationPolicy` to register and unregister `ConnectivityManager`
 *    callbacks on every refresh, forcing system-wide `ConnectivityService` `NetReassign` churn.
 * 2. Attaching a per-module `Profile` to ephemeral background WebViews spawns and retains one
 *    sandboxed renderer process per module even though background scripts run on an opaque document
 *    and perform cookie-aware requests natively through [ModuleBackend] (`ProfileStore`).
 *
 * Each run navigates to a unique `data:text/html` blank document so JS globals/timers start fresh,
 * awaits `refresh(context)` once (bounded by [RUN_TIMEOUT_MILLIS]), and resets to `about:blank` +
 * `onPause()` in `finally`. Pending bridge callbacks are dropped immediately once `closed` flips.
 */
class BackgroundModuleRunner(context: Context) {
    private val appContext = context.applicationContext
    private val store = ModuleStore(context)
    private val backend = ModuleBackend(context, store)

    /** Runs a single background refresh; throws on any failure for the service to record. */
    suspend fun run(module: InstalledModule, triggerContext: JSONObject? = null): BackgroundRunResult {
        requireNotNull(module.manifest.backgroundIntervalMinutes) { "模块未声明后台刷新入口。" }
        val scripts = withContext(Dispatchers.IO) {
            val entry = File(module.packageDir, BACKGROUND_ENTRY)
            require(entry.isFile) { "模块缺少 $BACKGROUND_ENTRY。" }
            // Shared front/back snapshot as of task start; the page gets it verbatim, so
            // readSnapshot() matches what the card-side localStorage entry would hold.
            val snapshot = synchronized(ContentOperations.lock) {
                runCatching { store.readSnapshot(module.manifest.id) }.getOrNull()
            }.orEmpty().trim()
            Scripts(
                bridge = appContext.assets.open(BRIDGE_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() },
                entry = entry.readText(Charsets.UTF_8),
                snapshot = snapshot.ifEmpty { "null" },
                context = triggerContext?.toString() ?: "null",
            )
        }
        try {
            return withTimeout(RUN_TIMEOUT_MILLIS) {
                hostMutex.withLock { execute(module, scripts) }
            }
        } catch (error: TimeoutCancellationException) {
            // Job cancellation is a stop signal; a module's own timeout is a failed attempt.
            throw IllegalStateException("后台刷新超过 ${RUN_TIMEOUT_MILLIS / 1000} 秒未完成，已取消本次执行。")
        }
    }

    private suspend fun execute(module: InstalledModule, scripts: Scripts): BackgroundRunResult =
        withContext(Dispatchers.Main.immediate) {
            val closed = AtomicBoolean(false)
            val didSync = AtomicBoolean(false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val loadResult = CompletableDeferred<Unit>()
            val runResult = CompletableDeferred<String>()
            val consoleError = AtomicReference<String?>(null)
            val host = obtainHost(appContext)
            val seq = runSeq.incrementAndGet()
            val runMarker = "bg-$seq-end"
            val runUrl = "data:text/html;charset=utf-8,$runMarker"
            val bridge = BackgroundBridge(
                moduleId = module.manifest.id,
                backend = backend,
                scope = scope,
                closed = closed,
                didSync = didSync,
                webView = { host.liveWebView() },
                onRunComplete = { runResult.complete(it) },
            )
            val activeRun = ActiveRun(
                runMarker = runMarker,
                runUrl = runUrl,
                bridge = bridge,
                loadResult = loadResult,
                runResult = runResult,
                consoleError = consoleError,
            )
            host.attachRun(activeRun)
            try {
                host.webView.onResume()
                host.webView.stopLoading()
                host.webView.loadUrl(runUrl)
                loadResult.await()
                // Inject as a quoted string and JSON.parse in the page: raw JSON text is not a
                // safe JS literal (U+2028/2029), while JSONObject.quote always is. EvaluateJavascript
                // keeps script text out of HTML, so "</script>" inside scripts is harmless.
                host.webView.evaluateJavascript(
                    "window.__rearCardBackgroundSnapshotText = ${JSONObject.quote(scripts.snapshot)};" +
                        "window.__rearCardBackgroundContextText = ${JSONObject.quote(scripts.context)};",
                    null,
                )
                host.webView.evaluateJavascript(scripts.bridge, null)
                host.webView.evaluateJavascript(scripts.entry, null)
                host.webView.evaluateJavascript(DRIVER_SCRIPT, null)
                val scriptError = runResult.await()
                if (scriptError.isNotEmpty()) {
                    val detail = consoleError.get()?.let { "$scriptError（控制台：$it）" } ?: scriptError
                    throw IllegalStateException("后台刷新脚本失败：$detail")
                }
                BackgroundRunResult(didSync = didSync.get())
            } finally {
                // Success, error, timeout or cancellation: no bridge callback survives this task.
                closed.set(true)
                scope.cancel()
                host.detachRun(activeRun)
                host.resetIdle()
            }
        }

    private class Scripts(val bridge: String, val entry: String, val snapshot: String, val context: String)

    private class ActiveRun(
        val runMarker: String,
        val runUrl: String,
        val bridge: BackgroundBridge,
        val loadResult: CompletableDeferred<Unit>,
        val runResult: CompletableDeferred<String>,
        val consoleError: AtomicReference<String?>,
    ) {
        fun matchesUrl(url: String?): Boolean =
            url != null && (url == runUrl || url.endsWith(runMarker))

        fun fail(error: Throwable) {
            loadResult.completeExceptionally(error)
            runResult.completeExceptionally(error)
        }
    }

    /**
     * Process-wide neutral WebView host. Keeps one WebView alive so Chromium registers its
     * network notifier once instead of thrashing ConnectivityService on every refresh, while
     * isolating each run via a fresh opaque `data:` document.
     */
    private class SharedWebViewHost(appContext: Context) {
        val activeRun = AtomicReference<ActiveRun?>(null)
        private val alive = AtomicBoolean(true)
        val webView: WebView = WebView(appContext).also { view ->
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = false
            view.settings.allowFileAccess = false
            view.settings.allowContentAccess = false
            view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            view.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        activeRun.get()?.consoleError?.set(message.message())
                    }
                    Log.w(LOG_TAG, "后台脚本控制台：${message.message()}")
                    return true
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    val run = activeRun.get() ?: return
                    if (run.matchesUrl(url)) {
                        run.loadResult.complete(Unit)
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    val run = activeRun.get() ?: return
                    if (request.isForMainFrame && run.matchesUrl(request.url?.toString())) {
                        run.fail(IllegalStateException("后台刷新页面加载失败：${error.description}"))
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    invalidateHost(this@SharedWebViewHost)
                    activeRun.get()?.fail(IllegalStateException("WebView 渲染进程已退出，后台刷新终止。"))
                    return true
                }
            }
            view.addJavascriptInterface(BackgroundBridgeRouter(activeRun), BRIDGE_NAME)
        }

        fun isAlive(): Boolean = alive.get()

        fun liveWebView(): WebView? = if (alive.get()) webView else null

        fun attachRun(run: ActiveRun) {
            activeRun.set(run)
        }

        fun detachRun(run: ActiveRun) {
            activeRun.compareAndSet(run, null)
        }

        fun resetIdle() {
            if (!alive.get()) return
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                // Per-instance pause only; never call global WebView.pauseTimers().
                webView.onPause()
            }
        }

        fun destroyDead() {
            if (!alive.compareAndSet(true, false)) return
            runCatching { webView.destroy() }
        }
    }

    private class BackgroundBridgeRouter(
        private val activeRun: AtomicReference<ActiveRun?>,
    ) {
        @JavascriptInterface
        fun invoke(requestId: String, payload: String) {
            activeRun.get()?.bridge?.invoke(requestId, payload)
        }

        @JavascriptInterface
        fun completeRun(message: String) {
            activeRun.get()?.bridge?.completeRun(message)
        }
    }

    companion object {
        internal const val RUN_TIMEOUT_MILLIS = 60_000L
        internal const val BRIDGE_NAME = "BridgeNative"
        private const val BRIDGE_ASSET = "background-bridge.js"
        private const val BACKGROUND_ENTRY = "background/main.js"
        private const val LOG_TAG = "CardBackgroundRefresh"

        private val hostMutex = Mutex()
        private val runSeq = AtomicLong(0L)
        private var cachedHost: SharedWebViewHost? = null

        /** Main thread only. */
        private fun obtainHost(appContext: Context): SharedWebViewHost {
            val current = cachedHost
            if (current != null && current.isAlive()) return current
            val created = SharedWebViewHost(appContext)
            cachedHost = created
            return created
        }

        /** Main thread only. */
        private fun invalidateHost(host: SharedWebViewHost) {
            if (cachedHost === host) cachedHost = null
            host.destroyDead()
        }

        /** Invoked after the entry script; reports "" on success or the refresh() failure. */
        private val DRIVER_SCRIPT = """
            (function () {
              function done(message) {
                try { window.BridgeNative.completeRun(String(message || '')); } catch (error) {}
              }
              if (typeof refresh !== 'function') {
                done('background/main.js 未定义 async function refresh()');
                return;
              }
              var context = null;
              try {
                if (typeof window.__rearCardBackgroundContextText === 'string' && window.__rearCardBackgroundContextText) {
                  context = JSON.parse(window.__rearCardBackgroundContextText);
                }
              } catch (ignored) { context = null; }
              try {
                Promise.resolve(refresh(context)).then(function () { done(''); },
                  function (error) { done(error && error.message ? error.message : String(error)); });
              } catch (error) {
                done(error && error.message ? error.message : String(error));
              }
            })();
        """.trimIndent()
    }
}

/**
 * Headless bridge object for background scripts, same submit-and-callback protocol as the
 * settings WebUI: invoke() returns to the JS thread immediately, backend work runs on IO,
 * the completion is posted into the live WebView. Once [closed] flips, no new operation
 * executes and no callback is posted.
 */
private class BackgroundBridge(
    private val moduleId: String,
    private val backend: ModuleBackend,
    private val scope: CoroutineScope,
    private val closed: AtomicBoolean,
    private val didSync: AtomicBoolean,
    private val webView: () -> WebView?,
    private val onRunComplete: (String) -> Unit,
) {
    fun invoke(requestId: String, payload: String) {
        if (closed.get()) return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val request = try {
                    JSONObject(payload)
                } catch (error: Exception) {
                    return@withContext invalidArgs()
                }
                val op = request.optString("op")
                if (op == "net.request" || op == "provider.call" || op == "provider.list") {
                    // Network requests take no local lock; a completed stop only drops the callback.
                    if (closed.get()) stopped() else execute(op, request)
                } else {
                    // Local ops run under the shared lock in the backend. Re-check closed inside
                    // that lock: a saveSnapshot that queued behind it must not write after a stop.
                    synchronized(ContentOperations.lock) {
                        if (closed.get()) stopped() else execute(op, request)
                    }
                }
            }
            if (closed.get()) return@launch
            val callback = "window.__rearCardBridgeComplete && " +
                "window.__rearCardBridgeComplete(${JSONObject.quote(requestId)},$result);"
            runCatching { webView()?.evaluateJavascript(callback, null) }
        }
    }

    private fun execute(op: String, request: JSONObject): JSONObject = try {
        val response = backend.execute(moduleId, op, request.optJSONObject("args"))
        if (response.optBoolean("ok") && (op == "card.saveSnapshot" || op == "provider.call" || op == "net.request")) {
            didSync.set(true)
        }
        response
    } catch (error: Exception) {
        invalidArgs()
    }

    /** Reports the driver outcome ('' = refresh() resolved) from the page JS thread. */
    fun completeRun(message: String) {
        if (closed.get()) return
        onRunComplete(message)
    }

    private fun stopped() = JSONObject().put("ok", false)
        .put("error", JSONObject().put("code", "STOPPED").put("message", "后台刷新已停止。"))

    private fun invalidArgs() = JSONObject().put("ok", false)
        .put("error", JSONObject().put("code", "INVALID_ARGS").put("message", "请求格式无效。"))
}
