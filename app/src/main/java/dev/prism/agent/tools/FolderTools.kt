package dev.prism.agent.tools

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import dev.prism.agent.AgentProfiles
import dev.prism.agent.GLOBAL_FOLDERS
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.io.InputStream

/** Compare verified source bytes with at most one extra byte from an external document provider. */
internal fun matchesExport(input: InputStream, expected: ByteArray): Boolean {
    val buffer = ByteArray(8192)
    var offset = 0
    while (offset < expected.size) {
        val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
        if (count <= 0) return false
        for (i in 0 until count) if (buffer[i] != expected[offset + i]) return false
        offset += count
    }
    return input.read() == -1
}

internal fun folderParts(path: String): List<String> {
    if (path.isEmpty()) return emptyList()
    val pieces = path.split('/')
    if (pieces.size > 32 || pieces.any { it.isBlank() || it in setOf(".", "..") || '\\' in it || it.any(Char::isISOControl) })
        throw ToolProblem("请提供授权目录内的相对路径，不能包含空段或上级路径。")
    return pieces
}

internal class FolderTools(context: Context, private val files: FileTools, private val agentId: String? = null) {
    private val resolver = context.contentResolver
    private val profiles = AgentProfiles(context)
    data class Grant(val id: String, val label: String, val uri: Uri, val write: Boolean,
                     val owners: Set<String>, val excluded: Set<String> = emptySet()) {
        fun json() = buildJsonObject {
            put("id", id); put("label", label); put("uri", uri.toString()); put("write", write)
        }
    }
    internal data class Entry(val id: String, val name: String, val mime: String, val size: Long?, val modified: Long?, val flags: Int?) {
        val dir get() = mime == Document.MIME_TYPE_DIR
        fun exportFileId(): String {
            if (dir) throw ToolProblem("目标位置已存在同名目录，请换名保存。")
            return id
        }
        fun json(path: String) = buildJsonObject {
            put("name", name); put("path", path); put("mime", mime); put("directory", dir)
            size?.let { put("bytes", it) }; modified?.let { put("lastModifiedMillis", it) }
        }
    }

    private fun grantId(uri: Uri) = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    fun grants(): List<Grant> = synchronized(grantLock) {
        val permissions = resolver.persistedUriPermissions.filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) }
            .associateBy { grantId(it.uri) }
        val assignments = profiles.folderAssignments(permissions.keys)
        val all = permissions.mapNotNull { (id, grant) ->
            val scopes = assignments.owners(id)
            if (scopes.isEmpty()) return@mapNotNull null
            val rawId = treeId(grant.uri)
            Grant(id, rawId.substringAfterLast('/').substringAfterLast(':').ifBlank { rawId }, grant.uri, grant.isWritePermission, scopes)
        }.sortedBy { it.label }
        if (agentId == null) return@synchronized all // Settings view only.
        val accessible = assignments.accessibleTo(agentId)
        val (allowed, denied) = all.partition { it.id in accessible }
        // A private subtree must not be reachable by traversing another grant's parent.
        val excluded = denied.groupBy { it.uri.authority }.mapValues { (_, grants) -> grants.map { treeId(it.uri) }.toSet() }
        allowed.mapNotNull {
            val rawId = treeId(it.uri)
            val blocked = excluded[it.uri.authority].orEmpty()
            if (rawId in blocked) null else it.copy(excluded = blocked)
        }
    }

    fun add(scope: String, uri: Uri, flags: Int) = synchronized(grantLock) {
        require(agentId == null && (scope == GLOBAL_FOLDERS || profiles.contains(scope))) { "目标智能体不存在。" }
        val root = treeId(uri)
        val current = grants().firstOrNull { it.uri.authority == uri.authority && treeId(it.uri) == root }
        require(current == null || (scope in current.owners && current.uri == uri)) {
            if (current != null && GLOBAL_FOLDERS in current.owners) "该文件夹已全局授权。设为专属前请先解除全局授权。"
            else "该文件夹已分配给智能体。更改范围前请先解除原授权。"
        }
        val access = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        require(access and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "系统未授予读取权限。" }
        // Replace stale ownership before an Android grant revoked outside Prism can reappear.
        val id = grantId(uri)
        if (current == null) profiles.setFolderOwners(id, setOf(scope))
        try { resolver.takePersistableUriPermission(uri, access) }
        catch (error: Exception) {
            if (current == null) profiles.setFolderOwners(id, emptySet())
            throw error
        }
    }

    fun remove(scope: String, folderId: String) = synchronized(grantLock) {
        val grant = grants().firstOrNull { it.id == folderId && scope in it.owners }
        require(agentId == null && grant != null) { "此目录授权已变化。" }
        val remaining = grant.owners - scope
        if (remaining.isEmpty()) resolver.releasePersistableUriPermission(grant.uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or if (grant.write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        profiles.setFolderOwners(folderId, remaining)
    }

    private fun fileUri(g: Grant, id: String) = DocumentsContract.buildDocumentUriUsingTree(g.uri, id)
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
    private fun lookup(uri: Uri) = resolver.query(uri, columns, null, null, null)?.use {
        if (it.moveToFirst()) readEntry(it).also { entry ->
            if (entry.id != DocumentsContract.getDocumentId(uri)) throw ToolProblem("文件提供方返回的条目标识不符。")
        } else null
    } ?: throw ToolProblem("文件提供方未返回刚操作条目的信息。请重新列出目录。")
    private fun children(g: Grant, parent: String, visit: (Entry) -> Boolean) {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(g.uri, parent)
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw ToolProblem("文件提供方暂时不能列出目录。")
        cursor.use {
            if (it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw ToolProblem("文件提供方报告目录读取失败。")
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) throw ToolProblem("目录正在加载，请稍后重试。")
            while (it.moveToNext()) {
                if (!visit(readEntry(it))) break
            }
        }
    }
    private fun child(g: Grant, parent: String, name: String): Entry? {
        var found: Entry? = null
        children(g, parent) {
            if (it.name == name) {
                if (it.id in g.excluded) throw ToolProblem("此目录不在当前智能体的授权范围内。")
                if (found != null) throw ToolProblem("目录中有重名条目，请在系统文件应用中区分。")
                found = it
            }
            true
        }
        return found
    }
    private fun directory(g: Grant, parts: List<String>): String {
        var id = treeId(g.uri)
        for (part in parts) id = child(g, id, part)?.takeIf { it.dir }?.id ?: throw ToolProblem("目录不存在：$part")
        return id
    }
    private fun basename(args: JsonObject, key: String): String =
        folderParts(args.string(key)).singleOrNull() ?: throw ToolProblem("$key 需要单个文件名。")

    fun call(name: String, args: JsonObject, taskId: String): JsonObject {
        check(agentId != null) { "目录操作需要当前任务的智能体。" }
        if (name == "list_folders") {
            args.only()
            return buildJsonObject { putJsonArray("folders") { grants().forEach {
                addJsonObject { put("folderId", it.id); put("name", it.label); put("writable", it.write)
                    put("scope", if (GLOBAL_FOLDERS in it.owners) "global" else "agent") }
            } } }
        }
        val g = grants().find { it.id == args.string("folderId") } ?: throw ToolProblem("请在数据管理或当前智能体中授权文件夹，再列出目录。")
        val path = if ("path" !in args || args["path"] == JsonPrimitive("")) emptyList() else folderParts(args.string("path"))
        val parent = directory(g, path)
        if (name == "list_folder_items") {
            args.only("folderId", "path", "offset", "limit")
            val offset = if ("offset" in args) args.integer("offset") else 0
            val limit = if ("limit" in args) args.integer("limit") else 60
            if (offset !in 0..1_000_000L || limit !in 1..150L) throw ToolProblem("offset 或 limit 超出范围。")
            val results = mutableListOf<Entry>()
            var visited = 0L
            children(g, parent) { if (it.id !in g.excluded && visited++ >= offset) results.add(it); results.size <= limit }
            return buildJsonObject {
                putJsonArray("items") { results.take(limit.toInt()).forEach { add(it.json((path + it.name).joinToString("/"))) } }
                put("nextOffset", if (results.size > limit) JsonPrimitive(offset + limit) else JsonNull)
            }
        }
        if (name == "import_folder_file") {
            args.only("folderId", "path", "name")
            val entry = child(g, parent, basename(args, "name"))?.takeUnless { it.dir } ?: throw ToolProblem("未找到文件。")
            return buildJsonObject { put("imported", files.importUri(fileUri(g, entry.id), taskId)) }
        }
        if (!g.write) throw ToolProblem("该目录仅授予读取权限。请在系统文件选择器重新授权。")
        return synchronized(writeLock) { when (name) {
            "create_folder" -> {
                args.only("folderId", "path", "name")
                val newName = basename(args, "name")
                val existing = child(g, parent, newName)
                if (existing != null && !existing.dir) throw ToolProblem("已存在同名文件。")
                val created = existing ?: lookup(DocumentsContract.createDocument(resolver, fileUri(g, parent), Document.MIME_TYPE_DIR, newName)
                    ?: throw ToolProblem("文件提供方拒绝创建目录。"))
                created.json((path + created.name).joinToString("/"))
            }
            "rename_folder_item" -> {
                args.only("folderId", "path", "name", "newName")
                val original = basename(args, "name"); val replacement = basename(args, "newName")
                val entry = child(g, parent, original) ?: throw ToolProblem("未找到原条目。")
                val renamed = if (original == replacement) entry else {
                    if (entry.dir && g.excluded.any { it.startsWith(entry.id + "/") })
                        throw ToolProblem("此目录包含其他智能体的专属目录，请在系统文件管理器中重命名。")
                    if (child(g, parent, replacement) != null) throw ToolProblem("目标名称已存在。")
                    lookup(DocumentsContract.renameDocument(resolver, fileUri(g, entry.id), replacement)
                        ?: throw ToolProblem("文件提供方拒绝重命名。"))
                }
                renamed.json((path + renamed.name).joinToString("/"))
            }
            "delete_folder_item" -> {
                args.only("folderId", "path", "name", "expectedModifiedMillis")
                val target = basename(args, "name")
                val entry = child(g, parent, target)
                if (entry != null) {
                    if ("expectedModifiedMillis" in args && entry.modified != args.integer("expectedModifiedMillis"))
                        throw ToolProblem("条目已变化，请重新列出后核对。")
                    if (entry.dir) throw ToolProblem("请在系统文件管理器中删除目录，系统可能递归删除目录内容。")
                    val uri = fileUri(g, entry.id)
                    val flags = entry.flags ?: throw ToolProblem("文件提供方缺少操作标志，无法核对移除方式。")
                    val removed = if (flags and Document.FLAG_SUPPORTS_REMOVE != 0)
                        DocumentsContract.removeDocument(resolver, uri, fileUri(g, parent))
                    else DocumentsContract.deleteDocument(resolver, uri)
                    if (!removed) throw ToolProblem("文件提供方拒绝删除。")
                    if (child(g, parent, target) != null) throw ToolProblem("条目仍然存在。")
                }
                buildJsonObject { put("status", if (entry == null) "already_absent" else "deleted"); put("name", target) }
            }
            "export_task_file" -> {
                args.only("folderId", "path", "fileId", "name")
                val id = args.string("fileId")
                val source = files.requireTaskFile(taskId, id)
                val newName = if ("name" in args) basename(args, "name") else source.name
                val existing = child(g, parent, newName)
                val existingId = existing?.exportFileId()
                if (existing?.size != null && existing.size != source.bytes)
                    throw ToolProblem("同名文件的大小不同，请换名保存。")
                val data = files.readBytes(taskId, id)
                val uri = existingId?.let { fileUri(g, it) } ?: DocumentsContract.createDocument(
                    resolver, fileUri(g, parent), source.mime, newName) ?: throw ToolProblem("无法创建目标文件。")
                try {
                    if (existing == null) resolver.openOutputStream(uri, "w")?.use { it.write(data) } ?: throw ToolProblem("无法写入目标文件。")
                    val identical = resolver.openInputStream(uri)?.use { matchesExport(it, data) } ?: false
                    if (!identical) throw ToolProblem("同名文件内容不同或未通过写后校验，请换名保存。")
                    val actual = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.requireStorageText(Document.COLUMN_DISPLAY_NAME) else null
                    } ?: throw ToolProblem("无法回读导出文件名。")
                    buildJsonObject { put("name", actual); put("sha256", source.sha256); put("bytes", source.bytes); put("verified", true) }
                } catch (ex: Exception) {
                    if (existing == null) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                    throw ex
                }
            }
            else -> throw ToolProblem("未知目录工具。")
        } }
    }

    companion object {
        private fun treeId(uri: Uri): String {
            if (!DocumentsContract.isTreeUri(uri)) throw ToolProblem("缺少已授权的目录标识。")
            return DocumentsContract.getTreeDocumentId(uri)?.takeIf { it.isNotBlank() }
                ?: throw ToolProblem("缺少已授权的目录标识。")
        }
        internal fun readEntry(cursor: Cursor) = Entry(cursor.requireStorageText(Document.COLUMN_DOCUMENT_ID),
            cursor.requireStorageText(Document.COLUMN_DISPLAY_NAME), cursor.requireStorageText(Document.COLUMN_MIME_TYPE),
            cursor.storageNumber(Document.COLUMN_SIZE)?.takeIf { it >= 0 },
            cursor.storageNumber(Document.COLUMN_LAST_MODIFIED)?.takeIf { it >= 0 },
            cursor.storageNumber(Document.COLUMN_FLAGS)?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt())
        private val writeLock = Any()
        private val grantLock = Any()
        private val dir = mapOf("folderId" to schemaField("string", "来自 list_folders 的用户授权目录 ID。"),
            "path" to schemaField("string", "可选的子目录相对路径；根目录省略此字段。"))
        private val item = dir + ("name" to schemaField("string", "当前目录下的准确条目名称。"))
        val definitions = listOf(
            tool("list_folders", "列出全局授权目录和当前智能体的专属目录，scope 分别为 global、agent。"),
            tool("list_folder_items", "列出授权目录或子目录的文件、大小和修改时间。", dir + mapOf(
                "offset" to schemaField("integer", "分页偏移。"), "limit" to schemaField("integer", "每页 1 至 150。")), setOf("path","offset","limit")),
            tool("create_folder", "在授权目录下建立子目录并回读。", item, setOf("path")),
            tool("import_folder_file", "将授权目录中的文件作为附件复制入当前任务。", item, setOf("path")),
            tool("export_task_file", "将当前任务文件校验后导出到授权目录，可指定新名称。", item + ("fileId" to schemaField("string","任务文件 ID。")), setOf("path","name")),
            tool("rename_folder_item", "按准确名称重命名授权目录中的条目并核对结果。", item + ("newName" to schemaField("string","目标名称。")), setOf("path")),
            tool("delete_folder_item", "按用户明确指令移除授权目录中的指定文件。先列出并核对时间。", item + ("expectedModifiedMillis" to schemaField("integer","已知时传列表中的修改时间以避免误删变更条目。")), setOf("path","expectedModifiedMillis")),
        )
    }
}
