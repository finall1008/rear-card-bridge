package dev.finall.rearcardbridge.module

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Discovers and invokes external Android apps that expose data to card modules via
 * `dev.finall.rearcardbridge.action.DATA_PROVIDER`.
 *
 * Only providers discovered through PackageManager with an explicit matching ContentProvider
 * owner can be called, preventing modules from probing arbitrary system or app providers.
 */
object ExternalDataProviders {
    const val ACTION_DATA_PROVIDER = "dev.finall.rearcardbridge.action.DATA_PROVIDER"
    const val META_AUTHORITY = "dev.finall.rearcardbridge.provider_authority"
    const val META_PROVIDER_ID = "dev.finall.rearcardbridge.provider_id"
    const val META_LABEL = "dev.finall.rearcardbridge.provider_label"
    const val API_VERSION = 1
    internal const val MAX_RESPONSE_CHARS = 1024 * 1024
    private val METHOD_PATTERN = Regex("[A-Za-z0-9._-]{1,64}")
    private val callExecutor = Executors.newCachedThreadPool()

    data class DiscoveredProvider(
        val packageName: String,
        val authority: String,
        val providerId: String,
        val label: String,
        val versionName: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("packageName", packageName)
            .put("authority", authority)
            .put("providerId", providerId)
            .put("label", label)
            .put("versionName", versionName)
    }

    class ProviderCallException(val code: String, message: String) : Exception(message)

    fun discover(context: Context): List<DiscoveredProvider> {
        val pm = context.packageManager
        val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(
                Intent(ACTION_DATA_PROVIDER),
                PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(ACTION_DATA_PROVIDER), PackageManager.GET_META_DATA)
        }
        val byAuthority = LinkedHashMap<String, DiscoveredProvider>()
        for (info in services) {
            val serviceInfo = info.serviceInfo ?: continue
            val pkg = serviceInfo.packageName ?: continue
            val meta = serviceInfo.metaData ?: continue
            val authority = meta.getString(META_AUTHORITY)?.trim().orEmpty()
            val providerId = meta.getString(META_PROVIDER_ID)?.trim().orEmpty()
            if (authority.isEmpty() || providerId.isEmpty()) continue
            if (!isAuthorityOwnedBy(pm, authority, pkg)) continue
            val label = meta.getString(META_LABEL)?.trim().orEmpty()
                .ifEmpty { info.loadLabel(pm).toString().trim() }
                .ifEmpty { providerId }
            val versionName = readVersionName(pm, pkg)
            byAuthority.putIfAbsent(
                authority,
                DiscoveredProvider(pkg, authority, providerId, label, versionName),
            )
        }
        return byAuthority.values.sortedWith(compareBy({ it.providerId }, { it.packageName }, { it.authority }))
    }

    fun isAuthorityOwnedBy(pm: PackageManager, authority: String, packageName: String): Boolean {
        val providerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveContentProvider(authority, 0)
        }
        return providerInfo?.packageName == packageName
    }

    private fun readVersionName(pm: PackageManager, packageName: String): String = runCatching {
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
        pkgInfo.versionName.orEmpty()
    }.getOrDefault("")

    fun discoverJson(context: Context): JSONArray = JSONArray().apply {
        discover(context).forEach { put(it.toJson()) }
    }

    fun call(
        context: Context,
        moduleId: String,
        authority: String,
        method: String,
        payload: Any?,
        timeoutMs: Int,
    ): Any? {
        val cleanAuthority = authority.trim()
        require(cleanAuthority.isNotEmpty()) { "provider.call 需要 authority。" }
        val cleanMethod = validateMethod(method)
        require(timeoutMs >= 0) { "timeoutMs 不能为负数；0 表示不设超时。" }
        val provider = discover(context).firstOrNull { it.authority == cleanAuthority }
            ?: throw ProviderCallException("PROVIDER_NOT_FOUND", "未找到可用的数据提供方：$cleanAuthority")

        val extras = Bundle().apply {
            putInt("api_version", API_VERSION)
            if (payload != null && payload !== JSONObject.NULL) {
                putString("payload", encodePayload(payload))
            }
        }
        val uri = Uri.parse("content://${provider.authority}")
        val future = callExecutor.submit(Callable {
            context.contentResolver.call(uri, cleanMethod, moduleId, extras)
        })
        val response = try {
            if (timeoutMs == 0) {
                future.get()
            } else {
                future.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            }
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            throw SocketTimeoutException("数据提供方调用超时。")
        } catch (error: java.util.concurrent.ExecutionException) {
            val cause = error.cause
            if (cause is SecurityException) {
                throw ProviderCallException("CALLER_DENIED", cause.message ?: "无权访问该数据提供方。")
            }
            if (cause is IllegalArgumentException) throw cause
            throw ProviderCallException("ERROR", cause?.message ?: "数据提供方调用失败。")
        }
        return parseResponseBundle(response)
    }

    internal fun validateMethod(method: String): String {
        val trimmed = method.trim()
        require(trimmed.matches(METHOD_PATTERN)) { "provider.call 方法名无效。" }
        return trimmed
    }

    internal fun encodePayload(payload: Any): String = when (payload) {
        is JSONObject, is JSONArray -> payload.toString()
        is String -> JSONObject.quote(payload)
        else -> payload.toString()
    }

    internal fun parseResponseBundle(bundle: Bundle?): Any? {
        if (bundle == null) {
            throw ProviderCallException("ERROR", "数据提供方未返回结果。")
        }
        return parseResponseFields(
            ok = bundle.getBoolean("ok", false),
            errorCode = bundle.getString("error_code"),
            errorMessage = bundle.getString("error_message"),
            payload = bundle.getString("payload"),
        )
    }

    internal fun parseResponseFields(
        ok: Boolean,
        errorCode: String?,
        errorMessage: String?,
        payload: String?,
    ): Any? {
        if (!ok) {
            val code = errorCode?.trim().orEmpty().ifEmpty { "ERROR" }
            val message = errorMessage?.trim().orEmpty().ifEmpty { "数据提供方调用失败。" }
            throw ProviderCallException(code, message)
        }
        return parsePayloadText(payload)
    }

    internal fun parsePayloadText(raw: String?): Any? {
        if (raw == null || raw.isBlank()) return JSONObject.NULL
        require(raw.length <= MAX_RESPONSE_CHARS) { "数据提供方返回内容过大。" }
        return try {
            JSONTokener(raw).nextValue()
        } catch (error: Exception) {
            throw ProviderCallException("INVALID_RESPONSE", "数据提供方返回的 JSON 无效。")
        }
    }
}
