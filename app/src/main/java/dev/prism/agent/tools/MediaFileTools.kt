package dev.prism.agent.tools

import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.util.Base64
import android.webkit.MimeTypeMap
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun imageTargetSize(width: Int, height: Int, maxEdge: Long): Pair<Int, Int> {
    val edge = maxOf(width, height)
    if (edge <= maxEdge) return width to height
    fun scaled(size: Int) = ((size * maxEdge + edge / 2) / edge).toInt().coerceAtLeast(1)
    return scaled(width) to scaled(height)
}

internal class MediaFileTools(private val context: Context, private val files: FileTools) {
    fun call(name: String, args: JsonObject, task: String): JsonObject = when (name) {
        "zip_task_files" -> {
            args.only("name", "fileIds")
            val ids = args["fileIds"] as? JsonArray ?: throw ToolProblem("fileIds 需要文件 ID 数组。")
            if (ids.size !in 1..128) throw ToolProblem("每个压缩包可选择 1–128 个文件。")
            val records = ids.map { files.requireTaskFile(task, (it as? JsonPrimitive)?.content.orEmpty()) }
            if (records.distinctBy { it.name }.size != records.size) throw ToolProblem("输入含同名文件，请先区分名称。")
            if (records.sumOf { it.bytes } > DocumentContents.MAX_IMPORT_BYTES) throw ToolProblem("输入超过 32 MiB。")
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip -> records.forEach { file ->
                zip.putNextEntry(ZipEntry(file.name).apply { time = 0 }); zip.write(files.readBytes(task, file.id)); zip.closeEntry()
            } }
            receipt(files.saveArtifact(task, args.string("name"), "zip", "application/zip", out.toByteArray()))
        }
        "list_zip_entries", "extract_zip_entry" -> {
            val listing = name == "list_zip_entries"
            if (listing) args.only("fileId","offset") else args.only("fileId","entry","name")
            val temp = File.createTempFile("prism-zip-", ".zip", context.cacheDir)
            try {
                temp.writeBytes(files.readBytes(task, args.string("fileId")))
                ZipFile(temp).use { zip ->
                    if (zip.size() > 4000) throw ToolProblem("归档超过 4000 项。")
                    if (listing) {
                        val off = if ("offset" in args) args.integer("offset") else 0L
                        if (off !in 0..zip.size().toLong()) throw ToolProblem("无效的归档偏移。")
                        val page = zip.entries().asSequence().drop(off.toInt()).take(100).toList()
                        buildJsonObject {
                            put("total", zip.size()); put("nextOffset", if (off + page.size < zip.size()) JsonPrimitive(off + page.size) else JsonNull)
                            putJsonArray("entries") { page.forEach { addJsonObject {
                                put("name", it.name.take(512)); put("bytes", it.size); put("directory", it.isDirectory)
                            } } }
                        }
                    } else {
                        val member = args.string("entry")
                        if (member.startsWith('/') || '\\' in member || member.split('/').any { it.isEmpty() || it in setOf(".","..") })
                            throw ToolProblem("无效的归档成员路径。")
                        val matches = zip.entries().asSequence().filter { it.name == member }.take(2).toList()
                        val e = matches.singleOrNull()?.takeUnless { it.isDirectory } ?: throw ToolProblem("成员不存在、重名或是目录。")
                        if (e.size > DocumentContents.MAX_IMPORT_BYTES) throw ToolProblem("成员超过 32 MiB。")
                        val bytes = zip.getInputStream(e).use { DocumentContents.boundedBytes(it, DocumentContents.MAX_IMPORT_BYTES) }
                        val original = member.substringAfterLast('/')
                        val default = DocumentContents.importName(original)
                        val dest = if ("name" in args) args.string("name") else default
                        val ext = extension(dest.trim()) ?: extension(default) ?: "bin"
                        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension(default) ?: ext) ?: "application/octet-stream"
                        receipt(files.saveArtifact(task, dest, ext, mime, bytes))
                    }
                }
            } catch (_: IOException) {
                throw ToolProblem("无法读取 ZIP 文件或写入提取结果，请核对存储空间、文件完整性以及归档是否加密。")
            } finally { temp.delete() }
        }
        "inspect_image", "preview_image", "convert_image" -> image(name, args, task)
        else -> throw ToolProblem("未知的媒体文件工具。")
    }

    private fun image(name: String, args: JsonObject, task: String): JsonObject {
        if (name == "convert_image") args.only("fileId","name","format","maxEdge","quality","rotation")
        else args.only("fileId")
        val bytes = files.readBytes(task, args.string("fileId"))
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
        if (info.outWidth !in 1..100000 || info.outHeight !in 1..100000) throw ToolProblem("Android 无法解码这张图片。")
        val orientation = runCatching {
            ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        }.getOrDefault(1)
        if (name == "inspect_image") return buildJsonObject {
            put("width", info.outWidth); put("height", info.outHeight); put("mime", info.outMimeType); put("exifOrientation", orientation)
        }
        val preview = name == "preview_image"
        val max = if ("maxEdge" in args) args.integer("maxEdge") else if (preview) 1024 else 2048
        val quality = if ("quality" in args) args.integer("quality") else 85
        val rotation = if ("rotation" in args) args.integer("rotation") else 0
        if (max !in 32..3072 || quality !in 1..100 || rotation !in listOf(0L,90L,180L,270L))
            throw ToolProblem("maxEdge 32–3072；quality 1–100；rotation 为 0、90、180 或 270。")
        val fmt = if (preview) "jpg" else args.string("format").lowercase().let { if (it == "jpeg") "jpg" else it }
        val encoding = when (fmt) {
            "jpg" -> Bitmap.CompressFormat.JPEG
            "png" -> Bitmap.CompressFormat.PNG
            "webp" -> Bitmap.CompressFormat.WEBP_LOSSY
            else -> throw ToolProblem("支持 jpg、png 或 webp。")
        }
        val options = BitmapFactory.Options()
        val rawEdge = maxOf(info.outWidth, info.outHeight)
        var sample = 1
        fun sampled(size: Int) = (size + sample - 1) / sample
        while (sampled(rawEdge) > max * 2 || sampled(info.outWidth).toLong() * sampled(info.outHeight) > 12_000_000)
            sample *= 2
        options.inSampleSize = sample
        val allocated = linkedSetOf<Bitmap>()
        try {
            val raw = BitmapFactory.decodeByteArray(bytes,0,bytes.size,options) ?: throw ToolProblem("图片解码失败。")
            allocated += raw
            val (width, height) = imageTargetSize(raw.width, raw.height, max)
            val resized = Bitmap.createScaledBitmap(raw, width, height, true)
            allocated += resized
            val matrix = Matrix().apply {
                when (orientation) {
                    2 -> setScale(-1f,1f); 3 -> setRotate(180f); 4 -> setScale(1f,-1f)
                    5 -> { setRotate(90f); postScale(-1f,1f) }; 6 -> setRotate(90f)
                    7 -> { setRotate(270f); postScale(-1f,1f) }; 8 -> setRotate(270f)
                }
                postRotate(rotation.toFloat())
            }
            var final = Bitmap.createBitmap(resized,0,0,resized.width,resized.height,matrix,true)
            allocated += final
            if (fmt == "jpg" && final.hasAlpha()) {
                val flat = Bitmap.createBitmap(final.width,final.height,Bitmap.Config.ARGB_8888)
                allocated += flat
                Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(final, 0f, 0f, null) }
                final = flat
            }
            val out = ByteArrayOutputStream()
            if (!final.compress(encoding,quality.toInt(),out)) throw ToolProblem("图片编码失败。")
            val result = out.toByteArray()
            val mime = if (fmt == "jpg") "image/jpeg" else "image/$fmt"
            return if (preview) buildJsonObject {
                put("width", final.width); put("height", final.height); put("mimeType", mime); put("data", Base64.encodeToString(result, Base64.NO_WRAP))
            } else {
                val filename = args.string("name")
                val extension = if (fmt == "jpg" && filename.trim().endsWith(".jpeg", true)) "jpeg" else fmt
                receipt(files.saveArtifact(task,filename,extension,mime,result))
            }
        } finally { allocated.forEach { it.recycle() } }
    }

    private fun receipt(file: PrismFile) = buildJsonObject { put("verified", true); put("file", file.json()) }
    companion object {
        private val extensionPattern = Regex("[a-z0-9]{1,10}")
        private fun extension(name: String) = name.substringAfterLast('.', "").lowercase().takeIf(extensionPattern::matches)
        private val id = mapOf("fileId" to schemaField("string","当前任务的文件 ID。"))
        private val name = "name" to schemaField("string","输出文件名。")
        val definitions = listOf(
            tool("inspect_image","读取图片像素尺寸、类型和 EXIF 方向。",id),
            tool("preview_image","将任务图片缩放成可供模型观察的图像。",id),
            tool("convert_image","按 EXIF 方向校正图片，再旋转、等比缩放和转格式，另存副本。",id + mapOf(name,
                "format" to schemaField("string","jpg、png 或 webp。"), "rotation" to schemaField("integer","额外顺时针旋转角度。"),
                "maxEdge" to schemaField("integer","最长边像素，最大 3072。"),"quality" to schemaField("integer","1–100，默认 85。")), setOf("maxEdge","quality","rotation")),
            tool("zip_task_files","将指定任务文件打包为 ZIP。", mapOf(name, "fileIds" to buildJsonObject { put("type","array"); putJsonObject("items"){put("type","string")} })),
            tool("list_zip_entries","分页列出 ZIP 内的文件及未压缩大小。",id + ("offset" to schemaField("integer","起始偏移。")), setOf("offset")),
            tool("extract_zip_entry","将一个指定 ZIP 成员提取为独立任务文件。",id + mapOf(name, "entry" to schemaField("string","归档内的准确成员名。")),setOf("name")),
        )
    }
}
