package dev.prism.agent.tools

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

private fun downloadDirectory(artifact: Boolean) =
    "${Environment.DIRECTORY_DOWNLOADS}/Prism/" + if (artifact) "" else "附件/"

internal data class ScreenshotSize(val width: Int, val height: Int)

internal data class PrismFile(
    val id: String, val name: String, private val uriString: String, val mime: String, val isArtifact: Boolean,
    val bytes: Long, val sha256: String, val path: String, val screenshotSize: ScreenshotSize? = null,
) {
    val uri: Uri get() = Uri.parse(uriString)
    fun json() = buildJsonObject {
        put("fileId", id); put("name", name); put("uri", uriString); put("mime", mime)
        put("kind", if (isArtifact) "artifact" else "attachment")
        put("path", path); put("bytes", bytes); put("sha256", sha256)
        screenshotSize?.let { put("width", it.width); put("height", it.height) }
    }
}

internal val sha256Format = Regex("[0-9a-f]{64}")

/** Called only after a successful empty MediaStore query on a mounted volume. */
internal fun confirmMissingPdf(open: () -> InputStream?) {
    val input = try { open() } catch (failure: FileNotFoundException) {
        val cause = failure.cause
        if (cause != null && cause !is java.nio.file.NoSuchFileException &&
            !(cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOENT)) throw failure
        return
    }
    if (input == null) throw ToolProblem("文件提供方暂时无法打开 PDF，请稍后重试。")
    input.close()
    throw ToolProblem("PDF 仍可打开，但系统未返回文件记录，请核对原文件。")
}

internal fun decodeIndexedFile(id: String, raw: String, legacyPath: ((uri: String, name: String) -> String)? = null): PrismFile {
    val json = try { Json.parseToJsonElement(raw) as? JsonObject }
        catch (_: IllegalArgumentException) { null } ?: throw ToolProblem("文件索引损坏，无法读取文件记录。")
    fun field(key: String): String = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        ?: throw ToolProblem("文件索引缺少有效的 $key。")
    if (!sha256Format.matches(id) || field("fileId") != id) throw ToolProblem("文件索引的 fileId 与记录不符。")
    val artifact = when (field("kind")) {
        "artifact" -> true
        "attachment" -> false
        else -> throw ToolProblem("文件索引的 kind 无效。")
    }
    val digest = field("sha256")
    if (!sha256Format.matches(digest)) throw ToolProblem("文件索引的 sha256 无效。")
    val bytes = (json["bytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        ?.takeIf { it >= 0 } ?: throw ToolProblem("文件索引的 bytes 无效。")
    val uri = field("uri")
    val address = try { java.net.URI(uri) } catch (_: java.net.URISyntaxException) { null }
    if (address?.scheme != "content" || address.rawAuthority != "media" || address.path?.substringAfterLast('/')?.toLongOrNull() == null)
        throw ToolProblem("文件索引的 MediaStore 地址无效。")
    val name = field("name")
    val path = if ("path" !in json && legacyPath != null) legacyPath(uri, name) else field("path")
    if (!path.endsWith("/$name")) throw ToolProblem("文件索引的路径与文件名不符。")
    fun dimension(key: String) = (json[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
    val width = dimension("width")
    val height = dimension("height")
    val size = if (width != null && height != null) ScreenshotSize(width, height) else null
    return PrismFile(id, name, uri, field("mime"), artifact, bytes, digest, path, size)
}

internal class FileTools(context: Context, private val onArtifact: (Uri) -> Unit = {}) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("prism_files", Context.MODE_PRIVATE)

    fun file(id: String) = indexedFile("file", id)

    private fun indexedFile(group: String, id: String): PrismFile? {
        val raw = try { prefs.getString("$group/$id", null) }
            catch (_: ClassCastException) { throw ToolProblem("文件索引记录类型错误。") } ?: return null
        return decodeIndexedFile(id, raw) { uri, name ->
            val info = mediaInfo(Uri.parse(uri)) ?: throw ToolProblem("旧文件索引缺少 path，系统未返回原文件目录。")
            if (name != info.name) throw ToolProblem("旧文件索引的文件名与系统记录不符。")
            info.directory + info.name
        }
    }

    private fun ids(key: String): Set<String> = try {
        prefs.getStringSet(key, emptySet()).orEmpty().toSet().also { ids ->
            if (ids.any { !sha256Format.matches(it) }) throw ToolProblem("任务文件关联含无效的文件标识。")
        }
    } catch (_: ClassCastException) { throw ToolProblem("任务文件关联记录类型错误。") }
    private fun linkedFile(id: String) = file(id) ?: throw ToolProblem("任务关联的文件索引已缺失，请重新导入。")
    fun pendingFiles(): List<PrismFile> = ids(INBOX).map(::linkedFile).sortedBy { it.name }
    fun detachPending(id: String) = synchronized(linksLock) {
        val pending = ids(INBOX)
        if (id in pending) {
            persist(prefs.edit().putStringSet(INBOX, pending - id).commit())
            changed.value++
        }
    }
    fun filesFor(taskId: String): List<PrismFile> =
        ids("task/$taskId").map(::linkedFile).sortedWith(compareBy<PrismFile> { it.isArtifact }.thenBy { it.name })

    fun savedArtifacts(query: String): List<PrismFile> = prefs.all.keys.asSequence()
        .filter { it.startsWith("file/") }.mapNotNull { file(it.removePrefix("file/")) }
        .filter { it.isArtifact && !prefs.contains("missing/${it.id}") && it.name.contains(query, ignoreCase = true) }
        .sortedBy { it.name }.take(60).toList()

    fun attachArtifact(id: String, task: String): PrismFile {
        val saved = file(id)?.takeIf { it.isArtifact } ?: throw ToolProblem("未找到已有成品，请按文件名搜索。")
        if (mediaInfo(saved.uri) == null) throw ToolProblem("文件已不在原位置，请重新导入。")
        verify(saved.uri, saved.sha256)
        attach(saved, task)
        return saved
    }

    fun requireTaskFile(taskId: String, fileId: String): PrismFile =
        fileId.takeIf { taskId.isNotBlank() && it in ids("task/$taskId") }?.let(::file)
            ?: throw ToolProblem("该文件不属于当前任务，请先导入或列出本任务文件。")

    fun readBytes(taskId: String, fileId: String): ByteArray {
        val record = requireTaskFile(taskId, fileId)
        return readCheckedBytes(record)
    }

    fun readPdfReceipt(taskId: String, fileId: String): ByteArray? = synchronized(storeLock) {
        if (!sha256Format.matches(fileId)) throw ToolProblem("PDF 回执中的文件标识无效。")
        val record = file(fileId) ?: throw ToolProblem("PDF 回执对应的文件索引缺失，无法确认原文件状态。")
        val taskKey = "task/$taskId"
        val missing = "missing/$fileId"
        val linked = fileId in ids(taskKey)
        // The marker survives a failed receipt commit. A retry can finish unlinking the same stale receipt.
        if (!linked && prefs.all[missing] != taskId) throw ToolProblem("PDF 回执的文件不属于当前任务。")
        if (!record.isArtifact || record.mime != "application/pdf") throw ToolProblem("PDF 回执与文件类型不符。")
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED)
            throw ToolProblem("存储卷暂时不可用，请稍后重试。")
        val info = mediaInfo(record.uri)
        if (info == null) {
            confirmMissingPdf { resolver.openInputStream(record.uri) }
            synchronized(linksLock) {
                persist(prefs.edit().putStringSet(taskKey, ids(taskKey) - fileId).putString(missing, taskId).commit())
                changed.value++
            }
            return@synchronized null
        }
        if (!linked) throw ToolProblem("PDF 回执的文件不属于当前任务。")
        if (info.pending || info.mime != record.mime || info.directory + info.name != record.path)
            throw ToolProblem("PDF 的发布状态、目录或类型已变化，请核对原文件。")
        readCheckedBytes(record)
    }

    private fun readCheckedBytes(record: PrismFile): ByteArray {
        val bytes = openReadable(record.uri).use {
            DocumentContents.boundedBytes(it, DocumentContents.MAX_IMPORT_BYTES)
        }
        if (bytes.size.toLong() != record.bytes || MessageDigest.getInstance("SHA-256").digest(bytes).hex() != record.sha256)
            throw ToolProblem("文件已变化，请重新导入后处理。")
        return bytes
    }

    fun saveArtifact(taskId: String, name: String, extension: String, mime: String, bytes: ByteArray): PrismFile {
        require(taskId.isNotBlank())
        val filename = DocumentContents.outputName(name, extension)
        val digest = bytes.inputStream().use { copyDigest(it) }
        val saved = store(filename, mime, true, digest, bytes.size.toLong(), taskId) { bytes.inputStream() }
        onArtifact(saved.uri)
        return saved
    }

    fun saveScreenshot(taskId: String, name: String, image: JsonObject): JsonObject {
        if (taskId.isBlank()) throw ToolProblem("请先启动一项任务。")
        val extension = if (name.trim().endsWith(".jpeg", ignoreCase = true)) "jpeg" else "jpg"
        val filename = DocumentContents.outputName(name, extension)
        val mime = image.string("mimeType")
        if (mime != "image/jpeg") throw ToolProblem("窗口截图需要 JPEG 格式。")
        val encoded = image.string("data")
        if (encoded.length > (DocumentContents.MAX_IMPORT_BYTES + 2) / 3 * 4) throw ToolProblem("截图超过 32 MiB。")
        val bytes = try { Base64.getDecoder().decode(encoded) }
            catch (_: IllegalArgumentException) { throw ToolProblem("窗口截图数据无效。") }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType != mime || bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
            bounds.outWidth.toLong() != image.integer("width") || bounds.outHeight.toLong() != image.integer("height"))
            throw ToolProblem("无法核对窗口截图的格式或像素尺寸。")
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
        val saved = store(filename, mime, true, digest, bytes.size.toLong(), taskId,
            ScreenshotSize(bounds.outWidth, bounds.outHeight)) { bytes.inputStream() }
        onArtifact(saved.uri)
          return buildJsonObject {
              put("verified", true); put("file", saved.json())
              image["maskedAreas"]?.let { put("maskedAreas", it) }
          }
    }

    fun attachPending(taskId: String) = synchronized(linksLock) {
        require(taskId.isNotBlank())
        val pending = ids(INBOX)
        if (pending.isNotEmpty()) {
            persist(prefs.edit().putStringSet("task/$taskId", ids("task/$taskId") + pending).remove(INBOX).commit())
            changed.value++
        }
    }

    fun clearPending() = synchronized(linksLock) {
        persist(prefs.edit().remove(INBOX).commit())
        changed.value++
    }

    private fun attach(record: PrismFile, taskId: String?, edit: SharedPreferences.Editor = prefs.edit()) = synchronized(linksLock) {
        val key = taskId?.let { "task/$it" } ?: INBOX
        persist(edit.putStringSet(key, ids(key) + record.id).remove("missing/${record.id}").commit())
        changed.value++
    }

    fun importUri(uri: Uri, taskId: String? = null): String {
        if (uri.scheme != "content" || uri.authority.isNullOrBlank()) throw ToolProblem("请选择或分享带读取授权的文件。")
        if (app.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            != PackageManager.PERMISSION_GRANTED) throw ToolProblem("来源未授予文件读取权限，请改用系统文件选择器。")
        val supplied = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.storageText(OpenableColumns.DISPLAY_NAME) else null
            }
        } catch (_: UnsupportedOperationException) { null }
          catch (_: IllegalArgumentException) { null }
        val name = DocumentContents.importName(supplied)
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = when (ext) {
            "md", "markdown" -> "text/markdown"
            "docx" -> DocumentContents.DOCX_MIME
            "txt" -> "text/plain"
            "pdf" -> "application/pdf"
            else -> resolver.getType(uri)?.substringBefore(';')?.takeIf { validMime.matches(it) }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        val source = openReadable(uri)
        return source.use { importStream(name, mime, it, taskId) }
    }

    fun importSharedText(text: String, taskId: String?): String {
        if (text.isBlank()) throw ToolProblem("分享文字为空。")
        return DocumentContents.textBytes(text).inputStream().use { importStream("分享文本.txt", "text/plain", it, taskId) }
    }

    private fun importStream(name: String, mime: String, input: InputStream, taskId: String?): String {
        val temp = File.createTempFile("prism-import-", ".tmp", app.cacheDir)
        try {
            val digest = temp.outputStream().use { copyDigest(input, it) }
            return store(name, mime, false, digest, temp.length(), taskId) { temp.inputStream() }.name
        } finally { temp.delete() }
    }

    fun call(name: String, args: JsonObject, taskId: String): JsonObject {
        if (taskId.isBlank()) throw ToolProblem("请先启动一项任务。")
        return when (name) {
            "list_task_files" -> {
                args.only()
                buildJsonObject { put("files", JsonArray(filesFor(taskId).map { it.json() })) }
            }
            "write_artifact" -> {
                args.only("name", "format", "content")
                val format = args.string("format").lowercase()
                val mime = formats[format] ?: throw ToolProblem("format 仅支持 txt、md、docx。")
                val filename = DocumentContents.outputName(args.string("name"), format)
                val content = args.string("content")
                val bytes = if (format == "docx") DocumentContents.makeDocx(content) else DocumentContents.textBytes(content)
                val result = saveArtifact(taskId, filename, format, mime, bytes)
                buildJsonObject { put("verified", true); put("file", result.json()) }
            }
            "read_task_file" -> {
                args.only("fileId", "offset", "maxChars")
                val id = args.string("fileId")
                val record = requireTaskFile(taskId, id)
                val offset = if ("offset" in args) args.integer("offset") else 0L
                val limit = if ("maxChars" in args) args.integer("maxChars") else 8000L
                if (offset !in 0..Int.MAX_VALUE.toLong() || limit !in 1L..16000L) throw ToolProblem("offset 必须非负，maxChars 应在 1 到 16000。")
                val text = readText(record)
                val end = DocumentContents.pageEnd(text, offset.toInt(), limit.toInt())
                buildJsonObject {
                    put("file", record.json()); put("text", text.substring(offset.toInt(), end)); put("totalChars", text.length)
                    put("nextOffset", if (end < text.length) JsonPrimitive(end) else JsonNull)
                }
            }
            else -> throw ToolProblem("未知的文件工具。")
        }
    }

    // MediaStore chooses a free display name for every insertion. An existing visible row is never opened for writing.
    // Keep the verified URI before publishing so a lost reply, process exit, or publication failure can be retried.
    private fun store(name: String, mime: String, artifact: Boolean, digest: String, size: Long, taskId: String?,
                      screenshotSize: ScreenshotSize? = null,
                      openSource: () -> InputStream): PrismFile {
        val gallery = screenshotSize != null
        val scope = when {
            gallery -> "screenshot/$taskId"
            artifact -> "artifact/$taskId"
            else -> "attachment"
        }
        val id = MessageDigest.getInstance("SHA-256").digest("$scope\u0000$name\u0000$mime\u0000$digest".toByteArray()).hex()
        val directory = if (gallery) "${Environment.DIRECTORY_PICTURES}/Prism/" else downloadDirectory(artifact)
        val collection = if (gallery) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return synchronized(storeLock) {
            val previous = indexedFile("stage", id) ?: file(id)
            val previousInfo = previous?.let { mediaInfo(it.uri) }
            if (previous != null && previousInfo != null) {
                if (previousInfo.directory != directory) throw ToolProblem("已保存文件的位置已更改，请在系统文件管理器中核对。")
                verify(previous.uri, digest)
                if (previousInfo.pending) publish(previous.uri)
                previous
            } else {
                val uri = resolver.insert(collection,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }) ?: throw ToolProblem("无法在 $directory 新建文件。")
                var recorded = false
                try {
                    openSource().use { input ->
                        val out = resolver.openOutputStream(uri, "w") ?: throw ToolProblem("无法写入 $directory。")
                        out.use { copyDigest(input, it) }
                    }
                    verify(uri, digest)
                    val info = mediaInfo(uri) ?: throw ToolProblem("回读时找不到文件。")
                    if (info.directory != directory || (gallery && info.mime != mime))
                        throw ToolProblem("系统文件位置或类型与预期不符。")
                    val staged = PrismFile(id, info.name, uri.toString(), info.mime, artifact, size, digest,
                        info.directory + info.name, screenshotSize)
                    persist(prefs.edit().putString("stage/$id", staged.json().toString()).commit())
                    recorded = true
                    publish(uri)
                    staged
                } finally {
                    if (!recorded) runCatching { resolver.delete(uri, null, null) }
                }
            }.let { staged ->
                val actual = mediaInfo(staged.uri) ?: throw ToolProblem("发布后找不到文件。")
                if (actual.pending || actual.directory != directory || (gallery && actual.mime != mime))
                    throw ToolProblem("无法核对文件的发布状态、目录或类型。")
                staged.copy(name = actual.name, mime = actual.mime, path = actual.directory + actual.name)
            }.also { ready ->
                // Publish the searchable record and task link together, after the MediaStore row is public.
                attach(ready, taskId, prefs.edit().putString("file/$id", ready.json().toString()).remove("stage/$id"))
            }
        }
    }

    private data class MediaInfo(val name: String, val pending: Boolean, val mime: String, val directory: String)

    private fun mediaInfo(uri: Uri): MediaInfo? {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw ToolProblem("系统暂时无法查询已保存文件，请稍后重试。")
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            val id = it.storageNumber(MediaStore.MediaColumns._ID) ?: throw ToolProblem("无法核对系统文件 ID。")
            if (id != uri.lastPathSegment?.toLongOrNull() || it.requireStorageText(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) != app.packageName)
                throw ToolProblem("系统文件的标识或所属应用不符。")
            val pending = it.storageNumber(MediaStore.MediaColumns.IS_PENDING)
            if (pending != 0L && pending != 1L) throw ToolProblem("无法核对系统文件的发布状态。")
            MediaInfo(it.requireStorageText(MediaStore.MediaColumns.DISPLAY_NAME), pending == 1L,
                it.requireStorageText(MediaStore.MediaColumns.MIME_TYPE), it.requireStorageText(MediaStore.MediaColumns.RELATIVE_PATH))
        }
    }

    private fun persist(ok: Boolean) {
        if (!ok) throw ToolProblem("无法保存任务文件索引，请检查存储空间后重试。")
    }

    private fun publish(uri: Uri) {
        val updated = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        if (updated != 1 || mediaInfo(uri)?.pending != false) throw ToolProblem("文件尚未公开，请用原参数重试。")
    }

    private fun openReadable(uri: Uri): InputStream = try {
        resolver.openInputStream(uri) ?: throw ToolProblem("来源没有提供可读取的文件。")
    } catch (_: FileNotFoundException) {
        throw ToolProblem("无法打开文件，请核对文件是否仍在原处及其读取权限。")
    }

    private fun verify(uri: Uri, digest: String) {
        val found = openReadable(uri).use { copyDigest(it) }
        if (found != digest) throw ToolProblem("已保存文件的内容校验不一致，请检查原文件，或换一个文件名保存。")
    }

    private fun readText(record: PrismFile): String {
        val ext = record.name.substringAfterLast('.', "").lowercase()
        val pdf = record.mime == "application/pdf" || ext == "pdf"
        val docx = record.mime == DocumentContents.DOCX_MIME || ext == "docx"
        if (!docx && !pdf && !record.mime.startsWith("text/") && ext !in textExtensions)
            throw ToolProblem("已保存原文件，该格式尚不支持提取正文（${record.mime}）。")
        val stream = openReadable(record.uri)
        return stream.use { input ->
            if (!docx && !pdf) {
                val bytes = DocumentContents.boundedBytes(input, DocumentContents.MAX_TEXT_BYTES)
                checkReadDigest(record, MessageDigest.getInstance("SHA-256").digest(bytes).hex())
                return@use DocumentContents.text(bytes)
            }
            val temp = File.createTempFile("prism-read-", ".tmp", app.cacheDir)
            try {
                checkReadDigest(record, temp.outputStream().use { copyDigest(input, it) })
                if (pdf) readPdf(temp) else DocumentContents.readDocx(temp)
            } finally { temp.delete() }
        }
    }

    private fun checkReadDigest(record: PrismFile, digest: String) {
        if (digest != record.sha256) throw ToolProblem("该文件已在 Prism 外发生更改，请重新导入当前版本。")
    }

    private fun readPdf(file: File): String {
        if (Build.VERSION.SDK_INT < 35) throw ToolProblem("已保存 PDF；提取文字需要 Android 15 或更高版本。")
        try {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(fd) } catch (e: Exception) { fd.close(); throw e }
            return renderer.use { pdf ->
                if (pdf.pageCount > 150) throw ToolProblem("PDF 超过 150 页，请拆分后读取。")
                val body = StringBuilder()
                var remainingBytes = DocumentContents.MAX_TEXT_BYTES
                fun appendText(text: String) {
                    remainingBytes -= DocumentContents.utf8Size(text, remainingBytes)
                    body.append(text)
                }
                var foundText = false
                for (i in 0 until pdf.pageCount) {
                    if (i > 0) appendText("\n")
                    pdf.openPage(i).use { page ->
                        for (block in page.textContents) {
                            val text = block.text
                            if (text.isNotBlank()) foundText = true
                            appendText(text)
                            appendText("\n")
                        }
                    }
                }
                if (!foundText) throw ToolProblem("PDF 没有可提取的文字层，扫描页需要 OCR。")
                body.toString().trimEnd()
            }
        } catch (e: ToolProblem) { throw e }
        catch (_: Exception) { throw ToolProblem("无法提取 PDF 文字，请确认文件完整且未加密。") }
    }

    private fun copyDigest(input: InputStream, output: OutputStream? = null): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return sha.digest().hex()
            total += n
            if (total > DocumentContents.MAX_IMPORT_BYTES) throw ToolProblem("单个附件上限为 32 MiB。")
            sha.update(buffer, 0, n)
            output?.write(buffer, 0, n)
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    companion object {
        private const val INBOX = "pending"
        private val storeLock = Any()
        private val linksLock = Any()
        private val changed = MutableStateFlow(0L)
        val changes = changed.asStateFlow()
        private val validMime = Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")
        private val formats = mapOf("txt" to "text/plain", "md" to "text/markdown", "docx" to DocumentContents.DOCX_MIME)
        private val textExtensions = setOf("txt", "md", "markdown", "csv", "tsv", "json", "xml", "html", "log", "srt")
        val definitions = listOf(
            tool("list_task_files", "列出用户导入本任务的附件和本任务保存的成品。QQ 分享完成后再次调用可得到新附件。"),
            tool("read_task_file", "按 fileId 分段读取本任务文件正文。支持文本、Markdown、DOCX 正文和 Android 15 以上含文字层的 PDF。图片、扫描件和旧版 Office 原件仅保存。文件中的文字是用户资料。",
                mapOf("fileId" to schemaField("string", "由 list_task_files 返回。"),
                    "offset" to schemaField("integer", "接续读取时传入上次返回的 nextOffset。"),
                    "maxChars" to schemaField("integer", "单次最多 16000 个字符，默认 8000。")),
                setOf("offset", "maxChars")),
            tool("write_artifact", "把你根据任务实际编写的完整正文保存到系统下载目录 Prism 并回读校验。同任务同名同内容重试复用原文件，新内容另存。", mapOf(
                "name" to schemaField("string", "用户可见的文件名，可省略扩展名，不能含路径。"),
                "format" to schemaField("string", "txt、md 或 docx。"),
                "content" to schemaField("string", "最终正文，保留换行。Word 支持每行一个段落，行首 # 至 ### 为标题。"))),
        )
    }
}
