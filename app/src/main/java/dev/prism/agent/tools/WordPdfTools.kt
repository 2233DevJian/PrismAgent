package dev.prism.agent.tools

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.*

internal class WordPdfTools(context: Context, private val files: FileTools) {
    private val app = context.applicationContext
    private val savedPdfs = app.getSharedPreferences("prism_pdf_recipes_v1", Context.MODE_PRIVATE)

    fun call(name: String, args: JsonObject, taskId: String): JsonObject = synchronized(documentLock) {
        when (name) {
            "inspect_docx" -> {
                args.only("fileId", "startParagraph", "limit")
                val record = source(args.string("fileId"), taskId, "docx")
                val outline = WordPackage.inspect(files.readBytes(taskId, record.id),
                    args.bounded("startParagraph", 1, 1..65000), args.bounded("limit", 20, 1..40))
                buildJsonObject {
                    put("file", record.json()); put("paragraphCount", outline.paragraphCount)
                    put("tableCount", outline.tableCount); put("mediaCount", outline.mediaCount)
                    put("nextParagraph", outline.nextParagraph?.let(::JsonPrimitive) ?: JsonNull)
                    putJsonArray("paragraphs") { outline.paragraphs.forEach {
                        addJsonObject { put("index", it.index); put("text", it.text); put("truncated", it.truncated)
                            it.style?.let { style -> put("style", style) } }
                    } }
                }
            }
            "edit_docx" -> {
                args.only("fileId", "name", "find", "replacement", "expected", "append", "table")
                val edit = parseWordEdit(args)
                val filename = DocumentContents.outputName(args.string("name"), "docx")
                val record = source(args.string("fileId"), taskId, "docx")
                val output = WordPackage.edit(files.readBytes(taskId, record.id), edit)
                val outline = WordPackage.inspect(output, 1, 1)
                val saved = files.saveArtifact(taskId, filename, "docx", DocumentContents.DOCX_MIME, output)
                buildJsonObject {
                    put("verified", true); put("file", saved.json()); put("sourceFileId", record.id)
                    put("replaced", if (edit.find == null) 0 else edit.expected)
                    put("paragraphCount", outline.paragraphCount); put("tableCount", outline.tableCount)
                }
            }
            "create_pdf" -> {
                args.only("name", "content")
                val text = args.string("content")
                if (text.length > 50000 || !validText(text)) throw ToolProblem("PDF 正文上限为 50000 字符，且须使用有效文字。")
                savePdf(taskId, args.string("name"), JsonPrimitive(text), null) { PdfPages.create(text) }
            }
            "assemble_pdf_pages" -> {
                args.only("name", "pages")
                val pages = parsePages(args)
                val records = pages.map { it.fileId }.distinct().map { source(it, taskId, "pdf") }
                if (records.size > 6 || records.sumOf { it.bytes } > 64L * 1024 * 1024)
                    throw ToolProblem("一次最多组合 6 份 PDF，来源合计上限 64 MiB。")
                val sources = mutableMapOf<String, File>()
                try {
                    for (record in records) sources[record.id] = temporary(files.readBytes(taskId, record.id))
                    savePdf(taskId, args.string("name"), buildJsonArray {
                        pages.forEach { addJsonArray { add(it.fileId); add(it.page) } }
                    }, pages.size) { PdfPages.assemble(pages, sources) }
                } finally { sources.values.forEach { it.delete() } }
            }
            "inspect_pdf", "read_pdf_page", "preview_pdf_page" -> {
                when (name) {
                    "inspect_pdf" -> args.only("fileId", "startPage", "limit")
                    "read_pdf_page" -> args.only("fileId", "page", "offset", "maxChars")
                    else -> args.only("fileId", "page", "maxEdge")
                }
                val record = source(args.string("fileId"), taskId, "pdf")
                val temp = temporary(files.readBytes(taskId, record.id))
                try { PdfPages.open(temp) { pdf ->
                    if (name == "inspect_pdf") {
                        val start = args.bounded("startPage", 1, 1..maxOf(1, pdf.pageCount))
                        val limit = args.bounded("limit", 12, 1..30)
                        val end = minOf(pdf.pageCount.toLong(), start.toLong() + limit - 1).toInt()
                        buildJsonObject {
                            put("file", record.json()); put("pageCount", pdf.pageCount)
                            put("pageTextSupported", Build.VERSION.SDK_INT >= 35)
                            put("nextPage", if (end < pdf.pageCount) JsonPrimitive(end + 1) else JsonNull)
                            putJsonArray("pages") { for (number in start..end) PdfPages.page(pdf, number) {
                                addJsonObject { put("page", number); put("widthPt", it.width); put("heightPt", it.height) }
                            } }
                        }
                    } else {
                        val number = args.requiredPage()
                        PdfPages.page(pdf, number) { page ->
                            if (name == "preview_pdf_page") {
                                val edge = args.bounded("maxEdge", 1100, 360..1600)
                                PdfPages.render(page, edge) { bitmap ->
                                    val out = ByteArrayOutputStream()
                                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 84, out)) throw ToolProblem("无法编码页面预览。")
                                    buildJsonObject {
                                        put("fileId", record.id); put("page", number); put("pageCount", pdf.pageCount)
                                        put("width", bitmap.width); put("height", bitmap.height); put("mimeType", "image/jpeg")
                                        put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                                    }
                                }
                            } else {
                                val offset = args.bounded("offset", 0, 0..1000000)
                                val limit = args.bounded("maxChars", 8000, 1..16000)
                                val supported = Build.VERSION.SDK_INT >= 35
                                val text = if (Build.VERSION.SDK_INT >= 35) buildString {
                                    for (item in page.textContents) {
                                        if (item.text.isEmpty()) continue
                                        if (item.text.length + 1L + length > 1000000)
                                            throw ToolProblem("本页文字过多，请使用页面预览。")
                                        if (isNotEmpty()) append('\n')
                                        append(item.text)
                                    }
                                } else ""
                                val end = DocumentContents.pageEnd(text, offset, limit)
                                buildJsonObject {
                                    put("fileId", record.id); put("page", number); put("pageCount", pdf.pageCount)
                                    put("textStatus", if (!supported) "unsupported_android_version"
                                        else if (text.isBlank()) "no_text_returned" else "available")
                                    put("text", text.substring(offset, end)); put("totalChars", text.length)
                                    put("nextOffset", if (end < text.length) JsonPrimitive(end) else JsonNull)
                                }
                            }
                        }
                    }
                } } finally { temp.delete() }
            }
            else -> throw ToolProblem("未知的 Word/PDF 工具。")
        }
    }

    private fun source(id: String, task: String, extension: String): PrismFile {
        val record = files.requireTaskFile(task, id)
        val mime = if (extension == "docx") DocumentContents.DOCX_MIME else "application/pdf"
        if (record.mime != mime && !record.name.endsWith(".$extension", true))
            throw ToolProblem("请选择本任务中 .$extension 格式的文件。")
        if (extension == "docx" && record.bytes > 16L * 1024 * 1024)
            throw ToolProblem("Word 编辑和结构检查支持 16 MiB 以内的 DOCX。")
        return record
    }

    private fun temporary(bytes: ByteArray): File {
        val tmp = File.createTempFile("prism-pages-", ".pdf", app.cacheDir)
        try { tmp.writeBytes(bytes); return tmp } catch (e: Exception) { tmp.delete(); throw e }
    }

    // Native PDF writers may include timestamps or implementation-dependent font metadata.
    // Remember the actual published artifact and stage its bytes before the first MediaStore write.
    private fun savePdf(task: String, name: String, recipe: JsonElement, rasterPages: Int?,
                        generate: () -> ByteArray): JsonObject {
        val filename = DocumentContents.outputName(name, "pdf")
        val fingerprint = buildJsonArray { add(task); add(filename); add(recipe) }.toString()
        val key = MessageDigest.getInstance("SHA-256").digest(fingerprint.toByteArray()).joinToString("") { "%02x".format(it) }
        val stageDirectory = File(app.noBackupFilesDir, "prism-pdf-recovery")
        if (!stageDirectory.isDirectory && !stageDirectory.mkdirs()) throw ToolProblem("无法创建 PDF 临时目录。")
        val staged = File(stageDirectory, "$key.pdf")
        val previousId = try { savedPdfs.getString(key, null) }
            catch (_: ClassCastException) { throw ToolProblem("PDF 回执类型无效，请核对存储记录。") }
        val previous = previousId?.let {
            val bytes = recoverPdfReceipt({ files.readPdfReceipt(task, it) }, { savedPdfs.edit().remove(key).commit() })
            bytes?.let(::temporary)
        }
        try {
            if (previous == null && !staged.isFile) {
                val otherFiles = stageDirectory.listFiles().orEmpty()
                // Stranded partial writes preceded publication. Keep all potentially published bytes
                // until their individual recipes have a receipt, even across interleaved retries.
                otherFiles.filter { it.extension == "tmp" }.forEach { it.delete() }
                otherFiles.filter { it.extension == "pdf" && savedPdfs.contains(it.nameWithoutExtension) }.forEach { it.delete() }
                val used = stageDirectory.listFiles().orEmpty().sumOf { it.length() }
                val bytes = generate()
                if (used + bytes.size > 64L * 1024 * 1024)
                    throw ToolProblem("未完成的 PDF 已占满恢复空间，请先重试此前未确认的保存。")
                val tmp = File.createTempFile("writing-", ".tmp", stageDirectory)
                try {
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(staged)) throw ToolProblem("无法暂存 PDF，请检查手机存储空间。")
                } finally { tmp.delete() }
            }
            val temp = previous ?: staged
            val count = try { PdfPages.open(temp) { it.pageCount } } catch (e: ToolProblem) {
                if (previous == null) staged.delete()
                throw e
            }
            if (count < 1 || rasterPages != null && count != rasterPages) {
                if (previous == null) staged.delete()
                throw ToolProblem("生成的 PDF 未通过页数检查。")
            }
            val out = temp.inputStream().use { DocumentContents.boundedBytes(it, DocumentContents.MAX_IMPORT_BYTES) }
            val saved = files.saveArtifact(task, filename, "pdf", "application/pdf", out)
            if ((previous == null || previousId != saved.id) && !savedPdfs.edit().putString(key, saved.id).commit())
                throw ToolProblem("PDF 已保存，重试原参数可恢复索引。")
            staged.delete()
            return buildJsonObject {
                put("verified", true); put("file", saved.json()); put("pageCount", count)
                put("rasterized", rasterPages != null)
            }
        } finally { previous?.delete() }
    }

    companion object {
        private val documentLock = Any()
        private fun JsonObject.bounded(key: String, default: Int, range: IntRange): Int {
            if (key !in this) return default
            val n = integer(key)
            if (n < range.first || n > range.last) throw ToolProblem("$key 应在 ${range.first} 至 ${range.last} 之间。")
            return n.toInt()
        }
        private fun JsonObject.requiredPage(): Int {
            if ("page" !in this) throw ToolProblem("请提供从 1 开始的页码 page。")
            return bounded("page", 1, 1..Int.MAX_VALUE)
        }
        private fun validText(value: String) = value.codePoints().allMatch {
            it in 0x20..0xd7ff || it in 0xe000..0xfffd || it in 0x10000..0x10ffff || it == 9 || it == 10 || it == 13
        }
        internal fun parseWordEdit(args: JsonObject): WordEdit {
            val find = if ("find" in args) args.string("find") else null
            val replacement = if ("replacement" in args) (args["replacement"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw ToolProblem("replacement 应为字符串，可为空。") else null
            if ((find == null) != (replacement == null) || (find == null && "expected" in args))
                throw ToolProblem("替换需同时提供 find 和 replacement。")
            if (find != null && (find == replacement || listOf(find, replacement.orEmpty()).any {
                    it.length > 4096 || !validText(it) || it.any { c -> c == '\r' || c == '\n' || c == '\t' }
                })) throw ToolProblem("替换前后文字须不同，各限 4096 字符，且位于一行内。")
            val append = if ("append" in args) args.string("append") else null
            if (append != null && (append.length > 32000 || !validText(append))) throw ToolProblem("追加正文无效或超过 32000 字符。")
            val table = if ("table" !in args) emptyList() else {
                val rows = args["table"] as? JsonArray ?: throw ToolProblem("table 应为行列数组。")
                if (rows.size !in 1..100) throw ToolProblem("表格应有 1 至 100 行。")
                rows.map { row ->
                    val cells = row as? JsonArray ?: throw ToolProblem("表格的每行应为字符串数组。")
                    if (cells.size !in 1..12) throw ToolProblem("每行应有 1 至 12 列。")
                    cells.map {
                        val text = (it as? JsonPrimitive)?.takeIf { cell -> cell.isString }?.content
                            ?: throw ToolProblem("单元格应为字符串。")
                        if (!validText(text) || text.length > 1024 || '\n' in text || '\r' in text) throw ToolProblem("单元格应为 1024 字符以内的单行文本。")
                        text
                    }
                }.also { result -> if (result.any { it.size != result.first().size }) throw ToolProblem("表格每行的列数应一致。") }
            }
            if (find == null && append == null && table.isEmpty()) throw ToolProblem("请指定替换、追加段落或追加表格。")
            return WordEdit(find, replacement, args.bounded("expected", 1, 1..256), append, table)
        }
        internal fun parsePages(args: JsonObject): List<SelectedPdfPage> {
            val pages = args["pages"] as? JsonArray ?: throw ToolProblem("pages 应为按输出顺序排列的数组。")
            if (pages.size !in 1..12) throw ToolProblem("一次可选取 1 至 12 页。")
            return pages.map {
                val page = it as? JsonObject ?: throw ToolProblem("每个选页须包含 fileId 和 page。")
                page.only("fileId", "page")
                SelectedPdfPage(page.string("fileId"), page.requiredPage())
            }
        }
        private val fileId = schemaField("string", "list_task_files 返回的当前任务文件 ID。")
        private val name = schemaField("string", "系统下载目录内的新文件名，可省略扩展名。")
        private val page = schemaField("integer", "页码，从 1 开始。")
        private fun arrayOfItems(description: String, items: JsonObject) = buildJsonObject {
            put("type", "array"); put("description", description); put("items", items)
        }
        val definitions = listOf(
            tool("inspect_docx", "按段落检查 Word 主体和表格内正文，列出样式、表格和媒体数量。", mapOf("fileId" to fileId,
                "startParagraph" to schemaField("integer", "起始段落，从 1 开始。"), "limit" to schemaField("integer", "1–40 段；每段预览至多 480 字符。")),
                setOf("startParagraph", "limit")),
            tool("edit_docx", "在原 DOCX 的副本中按准确次数替换普通正文，或追加段落、可编辑表格；可跨相邻格式片段。", mapOf(
                "fileId" to fileId, "name" to name, "find" to schemaField("string", "段落内连续原文，支持表格单元格。"),
                "replacement" to schemaField("string", "替换文字，空串可删除。"), "expected" to schemaField("integer", "预期匹配次数，默认 1，最多 256。"),
                "append" to schemaField("string", "文末普通正文，换行分段。"),
                "table" to arrayOfItems("文末等列数表格，最多 100 行 12 列。", arrayOfItems("一行", schemaField("string", "单元格正文。")))),
                setOf("find", "replacement", "expected", "append", "table")),
            tool("create_pdf", "用中文或其他文字生成自动分页的 A4 PDF，回读页数。", mapOf("name" to name,
                "content" to schemaField("string", "完整正文。换行分段，# 至 ### 加空格为标题。"))),
            tool("inspect_pdf", "查看 PDF 总页数、指定范围的页面尺寸与本机文字提取能力。", mapOf("fileId" to fileId,
                "startPage" to page, "limit" to schemaField("integer", "1–30 页，默认 12。")), setOf("startPage", "limit")),
            tool("read_pdf_page", "提取指定页的文字层。Android 15 起支持；空页、扫描页或低版本可改用页面预览。", mapOf(
                "fileId" to fileId, "page" to page, "offset" to schemaField("integer", "续读传 nextOffset。"),
                "maxChars" to schemaField("integer", "最多 16000，默认 8000。")), setOf("offset", "maxChars")),
            tool("preview_pdf_page", "返回指定 PDF 页的实际渲染图，可读取扫描件并检查图表和版面。", mapOf("fileId" to fileId,
                "page" to page, "maxEdge" to schemaField("integer", "图片长边 360–1600 像素，默认 1100。")), setOf("maxEdge")),
            tool("assemble_pdf_pages", "按指定顺序抽取或合并为图像型 PDF，长边 1200 像素；文字层、表单、链接和矢量将丢失。", mapOf(
                "name" to name, "pages" to arrayOfItems("按顺序列出 1–12 页，可重复，来自本任务最多 6 个 PDF。", buildJsonObject {
                    put("type", "object"); put("properties", JsonObject(mapOf("fileId" to fileId, "page" to page)))
                    put("required", buildJsonArray { add("fileId"); add("page") }); put("additionalProperties", false)
                }))),
        )
    }
}

internal fun recoverPdfReceipt(read: () -> ByteArray?, remove: () -> Boolean): ByteArray? {
    val bytes = read()
    if (bytes == null && !remove()) throw ToolProblem("无法更新已移除的 PDF 索引。")
    return bytes
}
