package dev.finall.rearcardbridge.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import dev.finall.rearcardbridge.BuildConfig
import dev.finall.rearcardbridge.live.ContentOperations
import dev.finall.rearcardbridge.live.LiveContentStore
import dev.finall.rearcardbridge.module.ModuleBackend
import dev.finall.rearcardbridge.module.ModuleStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Card-side bridge endpoint used by the MAML carrier protocol.
 *
 * The rear-screen host cannot reach the network itself; module scripts batch requests into
 * localStorage, the carrier's MAML FileBinder reads the outbox entry from the host's
 * JsCanvas SharedPreferences XML and submits it via ContentProviderBinder [query] on
 * `content://dev.finall.rearcardbridge.bridge/rpc/<groupId>` (with [call] `bridge_batch`
 * retained as a direct entry point). Synchronous results return immediately in the cursor
 * (`sync_results`), while network/provider requests run on a background executor and
 * return through [query] on `content://dev.finall.rearcardbridge.bridge/results/<groupId>`.
 *
 * In-memory async results are bounded and acknowledged by subsequent batches; a process
 * restart loses them and the card-side watchdog resends its batch.
 */
class BridgeProvider : ContentProvider() {
    private val executor = Executors.newCachedThreadPool()
    private val asyncResults = ConcurrentHashMap<String, LinkedHashMap<String, JSONObject>>()
    private val lastBatchResults = ConcurrentHashMap<String, Pair<String, String>>()
    private val chunkBuffers = ConcurrentHashMap<String, Array<String?>>()

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        if (method != "bridge_batch") {
            result.putString("batch", ""); return result
        }
        val context = requireNotNull(context)
        val (batch, syncResults) = processBatch(
            context,
            arg.orEmpty(),
            extras?.getString("payload").orEmpty(),
            fromXml = false,
        )
        result.putString("batch", batch)
        if (syncResults.isNotEmpty()) result.putString("sync_results", syncResults)
        return result
    }

    private fun processBatch(
        context: android.content.Context,
        groupId: String,
        rawPayload: String,
        fromXml: Boolean,
    ): Pair<String, String> {
        val moduleId = moduleForGroup(context, groupId) ?: return "" to ""
        val extracted = extractBridgeOutbox(rawPayload, fromXml)
        if (extracted.isEmpty()) return "" to ""
        val initialOutbox = runCatching { JSONObject(extracted) }.getOrNull() ?: return "" to ""
        val wireBatch = initialOutbox.optString("batch")
        if (wireBatch.isNotEmpty()) {
            lastBatchResults[groupId]?.takeIf { it.first == wireBatch }?.let {
                Log.i(TAG, "rpc dedup group=$groupId module=$moduleId batch=$wireBatch")
                return it
            }
        }
        val outbox = initialOutbox.optJSONObject("chunk")?.let { chunk ->
            val chunkId = chunk.optString("id")
            val index = chunk.optInt("index", -1)
            val total = chunk.optInt("total", 0)
            val data = chunk.optString("data")
            if (chunkId.isEmpty() || index !in 0 until total || total <= 0 || total > MAX_CHUNKS) {
                return "" to ""
            }
            val key = "$groupId:$chunkId"
            val parts = chunkBuffers.compute(key) { _, existing ->
                val arr = if (existing != null && existing.size == total) existing else arrayOfNulls(total)
                arr[index] = data
                arr
            } ?: return "" to ""
            if (parts.any { it == null }) {
                Log.i(TAG, "rpc chunk group=$groupId module=$moduleId chunkId=$chunkId part=${index + 1}/$total len=${data.length}")
                val ackOnly = JSONObject().put("batch", wireBatch).put("results", JSONObject()).toString()
                val response = wireBatch to ackOnly
                if (wireBatch.isNotEmpty()) lastBatchResults[groupId] = response
                return response
            }
            chunkBuffers.remove(key)
            val assembled = parts.joinToString(separator = "")
            Log.i(TAG, "rpc chunk assembled group=$groupId module=$moduleId chunkId=$chunkId parts=$total totalLen=${assembled.length}")
            runCatching { JSONObject(assembled) }.getOrNull() ?: return "" to ""
        } ?: initialOutbox
        val batch = wireBatch.ifEmpty { outbox.optString("batch") }

        val acks = outbox.optJSONArray("acks")
        val ackCount = acks?.length() ?: 0
        if (acks != null) {
            val stored = asyncResults[groupId]
            if (stored != null) synchronized(stored) {
                for (i in 0 until acks.length()) stored.remove(acks.optString(i))
            }
        }
        val backend = ModuleBackend(context)
        val sync = JSONObject()
        val requests = outbox.optJSONArray("requests")
        val ops = mutableListOf<String>()
        if (requests != null) {
            for (i in 0 until requests.length()) {
                val request = requests.optJSONObject(i) ?: continue
                val id = request.optString("id")
                if (id.isEmpty()) continue
                val op = request.optString("op")
                ops.add(op)
                val args = request.optJSONObject("args")
                if (op == "net.request" || op == "provider.call") {
                    executor.execute {
                        val value = runCatching { backend.execute(moduleId, op, args) }
                            .getOrElse { error ->
                                JSONObject().put("ok", false).put("error",
                                    JSONObject().put("code", "ERROR")
                                        .put("message", error.message ?: "请求失败"))
                            }
                        Log.i(TAG, "rpc async done group=$groupId module=$moduleId id=$id op=$op ok=${value.optBoolean("ok")}")
                        storeAsyncResult(groupId, id, value)
                        context.contentResolver.notifyChange(resultsUri(groupId), null)
                    }
                } else {
                    sync.put(id, runCatching { backend.execute(moduleId, op, args) }
                        .getOrElse { error ->
                            JSONObject().put("ok", false).put("error",
                                JSONObject().put("code", "ERROR")
                                    .put("message", error.message ?: "操作失败"))
                        })
                }
            }
        }
        Log.i(TAG, "rpc batch group=$groupId module=$moduleId batch=$batch acks=$ackCount ops=$ops syncCount=${sync.length()}")
        // The host only surfaces one HostVar change per MAML cycle to JS, so the
        // standalone bridge_outbox_ack var never arrives. Carry the batch id inside
        // sync_results instead — that var demonstrably reaches the card every time.
        val syncResults = JSONObject().put("batch", batch).put("results", sync).toString()
        val response = batch to syncResults
        if (batch.isNotEmpty()) lastBatchResults[groupId] = response
        return response
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val context = requireNotNull(context)
        val segments = uri.pathSegments
        require(uri.authority == AUTHORITY && segments.size == 2) {
            "未知内容地址。"
        }
        val groupId = segments[1]
        if (segments[0] == "rpc") {
            val (batch, syncResults) = processBatch(context, groupId, selection.orEmpty(), fromXml = true)
            return MatrixCursor(arrayOf("batch", "sync_results")).apply {
                addRow(arrayOf<Any>(batch, syncResults))
            }
        }
        require(segments[0] == "results") { "未知内容地址。" }
        val (config, configRev, refreshRev) = synchronized(ContentOperations.lock) {
            val moduleId = moduleForGroup(context, groupId)
                ?: throw IllegalArgumentException("分组未绑定模块。")
            val store = ModuleStore(context)
            val state = store.readState(moduleId)
            Triple(
                store.readConfig(moduleId),
                state.optLong("configRev", 0L),
                state.optLong("refreshRev", 0L),
            )
        }
        val payload = JSONObject()
            .put("config", config)
            .put("configRev", configRev)
            .put("refreshRev", refreshRev)
        val results = JSONObject()
        val stored = asyncResults[groupId]
        if (stored != null) synchronized(stored) {
            for ((id, value) in stored) results.put(id, value)
        }
        payload.put("results", results)
        // MatrixCursor rows ride a CursorWindow; keep the payload well below its limit.
        var text = payload.toString()
        if (stored != null && text.length > MAX_PAYLOAD_CHARS) synchronized(stored) {
            val iterator = stored.entries.iterator()
            while (iterator.hasNext() && text.length > MAX_PAYLOAD_CHARS) {
                iterator.next(); iterator.remove()
            }
            val trimmed = JSONObject()
                .put("config", config)
                .put("configRev", configRev)
                .put("refreshRev", refreshRev)
            val trimmedResults = JSONObject()
            for ((id, value) in stored) trimmedResults.put(id, value)
            text = trimmed.put("results", trimmedResults).toString()
        }
        return MatrixCursor(arrayOf("payload")).apply {
            addRow(arrayOf<Any>(text))
            setNotificationUri(context.contentResolver, uri)
        }
    }

    private fun storeAsyncResult(groupId: String, id: String, value: JSONObject) {
        val stored = asyncResults.getOrPut(groupId) { LinkedHashMap() }
        synchronized(stored) {
            stored[id] = value
            while (stored.size > MAX_RESULTS_PER_GROUP) {
                val eldest = stored.entries.iterator()
                if (!eldest.hasNext()) break
                eldest.next(); eldest.remove()
            }
        }
    }

    /** A group belongs to a module only when it was created by the bridge app itself. */
    private fun moduleForGroup(context: android.content.Context, groupId: String): String? =
        synchronized(ContentOperations.lock) {
            val binding = LiveContentStore(context).bindings().firstOrNull { it.id == groupId }
                ?: return@synchronized null
            if (binding.sourcePackage != context.packageName) return@synchronized null
            val moduleId = binding.key
            if (ModuleStore(context).get(moduleId) != null) moduleId else null
        }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.$AUTHORITY.results"
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException("只读接口")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("只读接口")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("只读接口")

    companion object {
        private const val TAG = "RearCardBridge"
        val AUTHORITY: String = BuildConfig.APPLICATION_ID + ".bridge"
        private const val MAX_RESULTS_PER_GROUP = 100
        private const val MAX_PAYLOAD_CHARS = 1_000_000
        private const val MAX_CHUNKS = 64
        private const val OUTBOX_OPEN_TAG = "<string name=\"bridge_outbox\">"
        private const val OUTBOX_CLOSE_TAG = "</string>"
        fun resultsUri(groupId: String): Uri = Uri.parse("content://$AUTHORITY/results/$groupId")
        fun rpcUri(groupId: String): Uri = Uri.parse("content://$AUTHORITY/rpc/$groupId")

        /**
         * Decodes the outbox JSON from either raw JSON ([fromXml] = false), a pre-stripped XML
         * text slice where `&quot;` may already have been unescaped in MAML ([fromXml] = true),
         * or a full `<string name="bridge_outbox">...</string>` XML element.
         */
        internal fun extractBridgeOutbox(raw: String, fromXml: Boolean = true): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.startsWith("<")) {
                val start = trimmed.indexOf(OUTBOX_OPEN_TAG)
                if (start < 0) return ""
                val contentStart = start + OUTBOX_OPEN_TAG.length
                val end = trimmed.indexOf(OUTBOX_CLOSE_TAG, contentStart)
                if (end <= contentStart) return ""
                return unescapeXmlText(trimmed.substring(contentStart, end))
            }
            return if (fromXml) unescapeXmlText(trimmed) else trimmed
        }

        private fun unescapeXmlText(text: String): String {
            if ('&' !in text) return text
            val out = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch == '&') {
                    val semi = text.indexOf(';', i + 1)
                    if (semi > i + 1 && semi - i <= 12) {
                        val entity = text.substring(i + 1, semi)
                        val decoded = decodeXmlEntity(entity)
                        if (decoded != null) {
                            out.append(decoded)
                            i = semi + 1
                            continue
                        }
                    }
                }
                out.append(ch)
                i++
            }
            return out.toString()
        }

        private fun decodeXmlEntity(entity: String): String? = when {
            entity == "quot" -> "\""
            entity == "amp" -> "&"
            entity == "lt" -> "<"
            entity == "gt" -> ">"
            entity == "apos" -> "'"
            entity.startsWith("#x") || entity.startsWith("#X") ->
                entity.substring(2).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) }
            entity.startsWith("#") ->
                entity.substring(1).toIntOrNull(10)?.takeIf { Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) }
            else -> null
        }
    }
}
