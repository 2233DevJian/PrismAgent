package dev.prism.agent.tools

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.prism.agent.runtime.replaceFile
import java.io.File
import java.io.FileNotFoundException

/** External viewers receive an immutable copy of the task file verified for this handoff. */
class SharedSnapshotProvider : ContentProvider() {
    override fun onCreate() = true

    private fun record(uri: Uri): PrismFile? {
        val ctx = context ?: return null
        val id = uri.pathSegments.singleOrNull().orEmpty()
        if (uri.authority != ctx.packageName + ".snapshots" || !sha256Format.matches(id))
            return null
        return try { FileTools(ctx).file(id)?.takeIf { snapshot(ctx, it).isFile } }
        catch (_: ToolProblem) { null }
        catch (_: SecurityException) { null }
    }

    override fun getType(uri: Uri) = record(uri)?.mime
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        val file = record(uri) ?: throw FileNotFoundException("Snapshot unavailable")
        return ParcelFileDescriptor.open(snapshot(requireNotNull(context), file), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val file = record(uri)
        val fields = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(fields).apply {
            if (file == null) return@apply
            addRow(fields.map { when (it) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.bytes
                else -> null
            } })
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    companion object {
        private fun snapshot(context: Context, file: PrismFile) = File(context.cacheDir, "shared-snapshots/${file.id}")

        internal fun prepare(context: Context, file: PrismFile, verifiedBytes: ByteArray): Uri {
            saveSharedSnapshot(snapshot(context, file), verifiedBytes)
            return Uri.Builder().scheme("content").authority(context.packageName + ".snapshots").appendPath(file.id).build()
        }
    }
}

private val snapshotLock = Any()
internal const val SHARE_READ_WINDOW_MS = 60 * 60 * 1000L
internal const val SHARE_EXPIRY_MS = 7 * 24 * SHARE_READ_WINDOW_MS
private const val SHARE_CACHE_BYTES = 128L * 1024 * 1024

internal fun saveSharedSnapshot(target: File, bytes: ByteArray, now: Long = System.currentTimeMillis(),
                                budget: Long = SHARE_CACHE_BYTES) = synchronized(snapshotLock) {
    val directory = requireNotNull(target.parentFile)
    if (!directory.isDirectory && !directory.mkdirs()) throw ToolProblem("无法创建分享缓存目录。")
    val entries = directory.listFiles() ?: throw ToolProblem("无法读取分享缓存目录。")
    // Interrupted atomic replacements can leave only their private temporary copy here.
    entries.filter { it.name.startsWith(".prism-") && it.extension == "tmp" }.forEach {
        if (!it.delete()) throw ToolProblem("无法清理分享临时文件。")
    }
    val others = entries.filter { it != target && it.isFile && sha256Format.matches(it.name) }.sortedBy { it.lastModified() }
    var total = others.sumOf { it.length() } + bytes.size
    for (old in others) {
        val age = now - old.lastModified()
        if (age < SHARE_READ_WINDOW_MS || (age < SHARE_EXPIRY_MS && total <= budget)) break
        val size = old.length()
        if (!old.delete()) throw ToolProblem("无法清理已过期的分享快照。")
        total -= size
    }
    if (total > budget) throw ToolProblem("最近一小时的分享文件已占满缓存，请稍后重试。")
    replaceFile(target) { temporary ->
        temporary.writeBytes(bytes)
        if (!temporary.setLastModified(now)) throw ToolProblem("无法更新时间，未生成分享快照。")
    }
}

