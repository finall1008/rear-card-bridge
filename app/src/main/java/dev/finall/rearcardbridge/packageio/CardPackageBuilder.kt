package dev.finall.rearcardbridge.packageio

import dev.finall.rearcardbridge.BuildConfig
import dev.finall.rearcardbridge.model.PreparedCardPackage
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Turns one HTML + JS zip into a rear-screen zip.
 * HTML structure is read with jsoup. Script text is concatenated, not parsed.
 */
class CardPackageBuilder {
    fun inspect(input: File): List<String> {
        openZip(input).use { zip ->
            return parse(zip).inputNames
        }
    }

    fun build(input: File, output: File, cardId: String): PreparedCardPackage {
        val canvasName = jsCanvasName(cardId)
        if (output.isDirectory) throw IllegalArgumentException("输出路径是目录")
        if (sameFile(input, output)) throw IllegalArgumentException("输出文件不能与输入压缩包相同")
        openZip(input).use { zip ->
            val loaded = parse(zip)
            val entryNames = writePackage(zip, loaded, output, canvasName)
            return PreparedCardPackage(output, entryNames)
        }
    }

    fun extractScript(input: File): String = openZip(input).use { parse(it).combinedScript }

    fun buildLiveCarrier(
        input: File?,
        output: File,
        cardId: String,
        contentUri: String,
        bridgeGroupId: String? = null,
        bridgeModuleId: String? = null,
    ): PreparedCardPackage {
        val name = jsCanvasName(cardId)
        require(!output.isDirectory) { "输出路径是目录" }
        if (input != null) {
            require(!sameFile(input, output)) { "输出文件不能与输入压缩包相同" }
            openZip(input).use { zip ->
                return PreparedCardPackage(
                    output,
                    writePackage(zip, parse(zip), output, name, live = true, contentUri = contentUri,
                        bridgeGroupId = bridgeGroupId, bridgeModuleId = bridgeModuleId),
                )
            }
        }
        val parent = requireNotNull(output.absoluteFile.parentFile)
        require(parent.isDirectory || parent.mkdirs()) { "无法创建输出目录" }
        val tmp = File(parent, "${output.name}.partial")
        try {
            ZipOutputStream(tmp.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.xml"))
                zip.write(liveManifestXml(name, contentUri, bridgeGroupId, bridgeModuleId).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            moveReplace(tmp, output)
        } catch (error: Exception) {
            tmp.delete()
            throw error
        }
        return PreparedCardPackage(output, listOf("manifest.xml"))
    }

    private class Loaded(
        val inputNames: List<String>,
        val entries: Map<String, ZipEntry>,
        val combinedScript: String,
        val copyPlan: Map<String, String>,
    )

    private fun parse(zip: ZipFile): Loaded {
        val entries = readEntries(zip)
        val index = entries["index.html"] ?: throw IllegalArgumentException("缺少 index.html")
        if ("main.js" !in entries) throw IllegalArgumentException("缺少 main.js")
        val doc = Jsoup.parse(readUtf8(zip, index), "", Parser.htmlParser())
        if (doc.selectFirst("canvas") == null) {
            throw IllegalArgumentException("缺少 canvas 元素")
        }
        checkHtmlImages(doc, entries)
        val combined = combineScripts(zip, doc, entries)
        return Loaded(
            inputNames = entries.keys.sorted(),
            entries = entries,
            combinedScript = combined,
            copyPlan = layout(entries.keys),
        )
    }

    private fun readEntries(zip: ZipFile): LinkedHashMap<String, ZipEntry> {
        val files = LinkedHashMap<String, ZipEntry>()
        val enumeration = zip.entries()
        while (enumeration.hasMoreElements()) {
            val entry = enumeration.nextElement()
            val raw = entry.name
            if (raw.isBlank()) continue
            val normalized = normalizeZipPath(raw)
            if (normalized.isEmpty() || entry.isDirectory || raw.endsWith("/")) continue
            if (files.put(normalized, entry) != null) {
                throw IllegalArgumentException("压缩包内存在重复路径：$normalized")
            }
        }
        return files
    }

    private fun combineScripts(zip: ZipFile, doc: Document, entries: Map<String, ZipEntry>): String {
        val parts = mutableListOf<String>()
        var sawMain = false
        for (script in doc.select("script")) {
            when (scriptKind(script.attr("type"))) {
                ScriptKind.MODULE ->
                    throw IllegalArgumentException("不支持 ES Module 脚本，请改成经典脚本")
                ScriptKind.OTHER -> continue
                ScriptKind.CLASSIC -> {
                    val src = script.attr("src").trim()
                    if (src.isEmpty()) {
                        val code = script.data()
                        if (code.isNotEmpty()) parts.add(code)
                    } else {
                        val path = localScriptPath(src)
                        val entry = entries[path] ?: throw IllegalArgumentException("找不到本地脚本：$path")
                        if (path == "main.js") sawMain = true
                        val code = readUtf8(zip, entry)
                        if (code.isNotEmpty()) parts.add(code)
                    }
                }
            }
        }
        if (!sawMain) {
            val code = readUtf8(zip, entries.getValue("main.js"))
            if (code.isNotEmpty()) parts.add(code)
        }
        return parts.joinToString("\n;\n")
    }

    private fun checkHtmlImages(doc: Document, entries: Map<String, ZipEntry>) {
        for (el in doc.select("img[src], image[src], image[href], source[src]")) {
            val raw = el.attr("src").ifBlank { el.attr("href") }.ifBlank { el.attr("xlink:href") }
            if (raw.isNotBlank()) requireLocalImage(raw, entries)
        }
        for (el in doc.select("[style]")) collectCssImages(el.attr("style"), entries)
        for (el in doc.select("style")) collectCssImages(el.data(), entries)
    }

    private fun collectCssImages(css: String, entries: Map<String, ZipEntry>) {
        for (match in CSS_URL.findAll(css)) {
            val raw = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: continue
            if (looksLikeImagePath(raw)) requireLocalImage(raw, entries)
        }
    }

    private fun requireLocalImage(raw: String, entries: Map<String, ZipEntry>) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return
        if (isRemote(trimmed)) throw IllegalArgumentException("不支持外部图片：$trimmed")
        val path = localPath(trimmed, "图片")
        if (!imageExists(path, entries)) throw IllegalArgumentException("找不到本地图片：$path")
    }

    private fun imageExists(path: String, entries: Map<String, ZipEntry>): Boolean {
        if (path in entries) return true
        if ("assets/$path" in entries) return true
        return path.startsWith("assets/") && path.removePrefix("assets/") in entries
    }

    /**
     * Keep every input file under assets/ without doubling that prefix.
     * Images are also stored at the package root relative path so JS references resolve.
     */
    private fun layout(names: Set<String>): LinkedHashMap<String, String> {
        val plan = LinkedHashMap<String, String>()
        fun claim(output: String, stored: String) {
            val previous = plan[output]
            if (previous == null) plan[output] = stored
            else if (previous != stored) throw IllegalArgumentException("输出路径冲突：$output")
        }
        for (stored in names.sorted()) {
            val underAssets = if (stored.startsWith("assets/")) stored else "assets/$stored"
            claim(underAssets, stored)
            if (!isImage(stored)) continue
            if (stored != underAssets) claim(stored, stored)
            if (stored.startsWith("assets/")) {
                val stripped = stored.removePrefix("assets/")
                if (stripped.isNotEmpty() && stripped != underAssets) claim(stripped, stored)
            }
        }
        return plan
    }

    private fun writePackage(
        zip: ZipFile,
        loaded: Loaded,
        output: File,
        canvasName: String,
        live: Boolean = false,
        contentUri: String? = null,
        bridgeGroupId: String? = null,
        bridgeModuleId: String? = null,
    ): List<String> {
        val parent = output.absoluteFile.parentFile
            ?: throw IllegalArgumentException("无法写入输出压缩包：没有父目录")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalArgumentException("无法写入输出压缩包：不能创建目录")
        }
        val tmp = File(parent, "${output.name}.partial")
        val entryNames = ArrayList<String>(loaded.copyPlan.size + 1)
        try {
            ZipOutputStream(tmp.outputStream()).use { out ->
                val manifest = (
                    if (live) liveManifestXml(canvasName, requireNotNull(contentUri), bridgeGroupId, bridgeModuleId)
                    else manifestXml(canvasName, loaded.combinedScript)
                ).toByteArray(Charsets.UTF_8)
                out.putNextEntry(ZipEntry("manifest.xml"))
                out.write(manifest)
                out.closeEntry()
                entryNames.add("manifest.xml")
                for (name in loaded.copyPlan.keys.sorted()) {
                    val stored = loaded.copyPlan.getValue(name)
                    out.putNextEntry(ZipEntry(name))
                    zip.getInputStream(loaded.entries.getValue(stored)).use { it.copyTo(out) }
                    out.closeEntry()
                    entryNames.add(name)
                }
            }
            moveReplace(tmp, output)
        } catch (error: IllegalArgumentException) {
            tmp.delete()
            throw error
        } catch (error: Exception) {
            tmp.delete()
            throw IllegalArgumentException("无法写入输出压缩包：${error.message ?: error.javaClass.simpleName}")
        }
        return entryNames
    }

    private fun manifestXml(canvasName: String, script: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<Widget version=\"2\" frameRate=\"30\" screenWidth=\"912\" clearCanvas=\"true\">\n")
        append("  <JsCanvas name=\"")
        append(canvasName)
        append("\" w=\"#view_width\" h=\"#view_height\">\n")
        append("    <Script>")
        append(cdata(script))
        append("</Script>\n")
        append("  </JsCanvas>\n")
        append("</Widget>\n")
    }

    /**
     * Live carrier manifest. With a module id it additionally wires the zero-MethodCommand
     * bridge protocol: MAML uses built-in FileBinder to read the JsCanvas SharedPreferences XML
     * written from localStorage, slices out `<string name="bridge_outbox">...</string>`, and
     * forwards unseen batches via ContentProviderBinder (`/rpc/<groupId>`), publishing acks /
     * synchronous results / polled async results back as HostVars.
     */
    private fun liveManifestXml(
        canvasName: String,
        contentUri: String,
        bridgeGroupId: String? = null,
        bridgeModuleId: String? = null,
    ): String {
        val bridge = if (bridgeGroupId != null && bridgeModuleId != null) {
            bridgeManifestSection(canvasName)
        } else ""
        val bridgeBinders = if (bridgeGroupId != null && bridgeModuleId != null) """
            <ContentProviderBinder name="bridge_results_source" uri="content://${BuildConfig.APPLICATION_ID}.bridge/results/${xmlAttr(bridgeGroupId)}" columns="payload" updateInterval="1">
              <Variable name="bridge_results" type="string" column="payload" row="0"/>
            </ContentProviderBinder>
            <ContentProviderBinder name="bridge_rpc_source" uri="content://${BuildConfig.APPLICATION_ID}.bridge/rpc/${xmlAttr(bridgeGroupId)}" columns="batch,sync_results" whereExp="@bridge_outbox" queryAtStart="false">
              <Variable name="bridge_outbox_ack" type="string" column="batch" row="0"/>
              <Variable name="bridge_sync" type="string" column="sync_results" row="0"/>
            </ContentProviderBinder>
            <FileBinder name="bridge_sp_scan" dir="$HOST_SHARED_PREFS_DIR" filter="xml">
              <Variable name="bridge_sp_probe_name" type="string" index="#bridge_sp_probe"/>
            </FileBinder>
            <FileBinder name="bridge_sp_file" dir="$HOST_SHARED_PREFS_DIR" filter="xml">
              <Variable name="bridge_sp_file_name" type="string" index="#bridge_sp_idx"/>
              <Variable name="bridge_sp_xml" type="text" index="#bridge_sp_idx"/>
              <Trigger>
                <IfCommand ifCondition="and(eqs(@bridge_sp_file_name,@bridge_sp_target),gt(len(@bridge_sp_xml),0))">
                  <Consequent>
                    <VariableCommand name="bridge_ob_start" expression="strIndexOf(@bridge_sp_xml,'&lt;string name=&quot;bridge_outbox&quot;&gt;')"/>
                    <IfCommand ifCondition="ge(#bridge_ob_start,0)">
                      <Consequent>
                        <VariableCommand name="bridge_ob_tail" expression="substr(@bridge_sp_xml,#bridge_ob_start)" type="string"/>
                        <VariableCommand name="bridge_ob_end" expression="strIndexOf(@bridge_ob_tail,'&lt;/string&gt;')"/>
                        <IfCommand ifCondition="gt(#bridge_ob_end,29)">
                          <Consequent>
                            <VariableCommand name="bridge_ob_raw" expression="substr(@bridge_ob_tail,29,#bridge_ob_end-29)" type="string"/>
                            <VariableCommand name="bridge_outbox" expression="strReplace(@bridge_ob_raw,'&amp;quot;','&quot;')" type="string"/>
                            <IfCommand ifCondition="and(lt(len(@bridge_outbox),450000),not(eqs(@bridge_outbox,@bridge_outbox_seen)))">
                              <Consequent>
                                <VariableCommand name="bridge_outbox_seen" expression="@bridge_outbox" type="string"/>
                                <BinderCommand name="bridge_rpc_source" command="refresh"/>
                              </Consequent>
                            </IfCommand>
                          </Consequent>
                        </IfCommand>
                      </Consequent>
                    </IfCommand>
                  </Consequent>
                </IfCommand>
              </Trigger>
            </FileBinder>""" else ""
        val bridgeHostVars = if (bridgeGroupId != null && bridgeModuleId != null) """
            <HostVar name="bridge_results" type="string"/>
            <HostVar name="bridge_outbox_ack" type="string"/>
            <HostVar name="bridge_sync" type="string"/>""" else ""
        return """
        <?xml version="1.0" encoding="UTF-8"?>
        <Widget version="2" frameRate="30" screenWidth="912" clearCanvas="true">
          <VariableBinders>
            <ContentProviderBinder name="bridge_live_source" uri="${xmlAttr(contentUri)}" columns="payload" updateInterval="1">
              <Variable name="bridge_live_payload" type="string" column="payload" row="0"/>
            </ContentProviderBinder>$bridgeBinders
          </VariableBinders>$bridge
          <JsCanvas name="${xmlAttr(canvasName)}" w="#view_width" h="#view_height">
            <HostVar name="bridge_live_payload" type="string"/>$bridgeHostVars
            <Script>${cdata(LiveCarrierRuntime.script(canvasName, bridgeModuleId))}</Script>
          </JsCanvas>
        </Widget>
    """.trimIndent().trim()
    }

    /**
     * Native-side half of the bridge protocol using only built-in MAML binders (no MethodCommand
     * or FieldCommand, compatible with HyperOS 4.1 MethodCommandAllowlist). JsCanvas localStorage
     * writes to jscanvas_<canvasName.hashCode hex>_<customEditLocalId|0>.xml; this tick locates
     * that file's FileBinder index and refreshes bridge_sp_file every 150 ms.
     */
    private fun bridgeManifestSection(canvasName: String): String {
        val prefsHash = Integer.toHexString(canvasName.hashCode())
        return """
          <Var name="bridge_tick" expression="int(#time/50)" threshold="1">
            <Trigger>
              <VariableCommand name="bridge_sp_target" expression="'jscanvas_${prefsHash}_' + ifelse(eq(len(@customEditLocalId),0),'0',@customEditLocalId) + '.xml'" type="string"/>
              <IfCommand ifCondition="not(eqs(@bridge_sp_file_name,@bridge_sp_target))">
                <Consequent>
                  <VariableCommand name="bridge_sp_found" expression="0"/>
                  <BinderCommand name="bridge_sp_scan" command="refresh"/>
                  <LoopCommand indexName="bridge_sp_probe" begin="0" count="#bridge_sp_scan.count" loopCondition="eq(#bridge_sp_found,0)">
                    <BinderCommand name="bridge_sp_scan" command="refresh"/>
                    <IfCommand ifCondition="eqs(@bridge_sp_probe_name,@bridge_sp_target)">
                      <Consequent>
                        <VariableCommand name="bridge_sp_idx" expression="#bridge_sp_probe"/>
                        <VariableCommand name="bridge_sp_found" expression="1"/>
                      </Consequent>
                    </IfCommand>
                  </LoopCommand>
                </Consequent>
              </IfCommand>
              <IfCommand ifCondition="or(eq(#bridge_sp_found,1),eqs(@bridge_sp_file_name,@bridge_sp_target))">
                <Consequent>
                  <BinderCommand name="bridge_sp_file" command="refresh"/>
                </Consequent>
              </IfCommand>
            </Trigger>
          </Var>"""
    }

    private fun openZip(input: File): ZipFile {
        if (!input.isFile) throw IllegalArgumentException("找不到输入压缩包：${input.path}")
        try {
            return ZipFile(input)
        } catch (error: ZipException) {
            throw IllegalArgumentException("无法读取 ZIP 压缩包：${error.message ?: "格式无效"}")
        } catch (error: IOException) {
            throw IllegalArgumentException("无法读取 ZIP 压缩包：${error.message ?: "读取失败"}")
        }
    }

    private fun readUtf8(zip: ZipFile, entry: ZipEntry): String {
        try {
            val text = zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.UTF_8)
            return text.removePrefix("\uFEFF")
        } catch (error: IOException) {
            throw IllegalArgumentException("无法读取压缩包条目：${entry.name}")
        }
    }

    private enum class ScriptKind { CLASSIC, MODULE, OTHER }

    private fun scriptKind(typeRaw: String): ScriptKind {
        val base = typeRaw.trim().lowercase().substringBefore(';').trim()
        return when {
            base.isEmpty() || base in CLASSIC_TYPES -> ScriptKind.CLASSIC
            base == "module" -> ScriptKind.MODULE
            else -> ScriptKind.OTHER
        }
    }

    private fun localScriptPath(raw: String): String {
        val trimmed = raw.trim()
        if (isRemote(trimmed)) throw IllegalArgumentException("不支持外部脚本：$trimmed")
        val path = localPath(trimmed, "脚本")
        if (!path.endsWith(".js", ignoreCase = true)) {
            throw IllegalArgumentException("不支持的脚本格式：$trimmed")
        }
        return path
    }

    private fun localPath(raw: String, kind: String): String {
        val trimmed = raw.trim()
        val withoutHash = trimmed.substringBefore('#')
        if ('?' in withoutHash) throw IllegalArgumentException("${kind}路径不能包含查询参数：$trimmed")
        val decoded = percentDecode(withoutHash)
        val path = try {
            normalizeZipPath(decoded)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("${kind}路径非法：$trimmed")
        }
        if (path.isEmpty()) throw IllegalArgumentException("${kind}路径非法：$trimmed")
        return path
    }

    private fun normalizeZipPath(raw: String): String {
        val cleaned = raw.replace('\\', '/')
        if ('\u0000' in cleaned) throw IllegalArgumentException("压缩包路径不能包含空字符")
        if (cleaned.startsWith('/')) throw IllegalArgumentException("压缩包路径不能是绝对路径：$raw")
        val parts = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return ""
        if (parts.any { it == ".." }) throw IllegalArgumentException("压缩包路径不能跳出当前目录：$raw")
        if (':' in parts[0]) throw IllegalArgumentException("压缩包路径不能是绝对路径：$raw")
        return parts.joinToString("/")
    }

    private fun percentDecode(value: String): String {
        if ('%' !in value) return value
        return try {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("路径无法解码：$value")
        }
    }

    private fun isRemote(raw: String): Boolean {
        val lower = raw.trim().lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("//") ||
            lower.startsWith("file:") ||
            lower.startsWith("blob:")
    }

    private fun looksLikeImagePath(raw: String): Boolean {
        val path = raw.trim().substringBefore('#').substringBefore('?')
        return isImage(path)
    }

    private fun isImage(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXT
    }

    private fun sameFile(left: File, right: File): Boolean =
        try {
            left.canonicalFile == right.canonicalFile
        } catch (_: IOException) {
            left.absoluteFile == right.absoluteFile
        }

    private fun moveReplace(tmp: File, output: File) {
        try {
            Files.move(
                tmp.toPath(),
                output.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            tmp.copyTo(output, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private const val HOST_SHARED_PREFS_DIR =
            "/data/user_de/0/com.xiaomi.subscreencenter/shared_prefs"
        private val CLASSIC_TYPES = setOf(
            "text/javascript",
            "application/javascript",
            "text/ecmascript",
            "application/ecmascript",
        )
        private val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "svg")
        private val CSS_URL = Regex("""(?i)url\(\s*(?:"([^"]*)"|'([^']*)'|([^)'"\s]+))\s*\)""")

        private fun cdata(script: String): String {
            val body = script.replace("]]>", "]]]]><![CDATA[>")
            return "<![CDATA[\n$body\n]]>"
        }

        private fun xmlAttr(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }

        private fun jsCanvasName(cardId: String): String {
            val trimmed = cardId.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("卡片 ID 不能为空")
            val mapped = buildString(trimmed.length) {
                for (ch in trimmed) {
                    append(
                        when {
                            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                                ch == '.' || ch == '_' || ch == '-' -> ch
                            else -> '_'
                        },
                    )
                }
            }
            return if (mapped[0].isLetter() || mapped[0] == '_') mapped else "n$mapped"
        }
    }
}
