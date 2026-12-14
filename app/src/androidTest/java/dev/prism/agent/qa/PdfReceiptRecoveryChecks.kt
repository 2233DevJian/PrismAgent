package dev.prism.agent.qa

import android.content.Context
import android.net.Uri
import dev.prism.agent.tools.FileTools
import dev.prism.agent.tools.ToolProblem
import dev.prism.agent.tools.WordPdfTools
import java.util.UUID
import kotlinx.serialization.json.*

internal fun verifyPdfReceiptRecovery(context: Context) {
    val task = "qa-pdf-${UUID.randomUUID()}"
    val uris = mutableSetOf<Uri>()
    val ids = mutableSetOf<String>()
    val files = FileTools(context) { uris.add(it) }
    val pdf = WordPdfTools(context, files)
    val index = context.getSharedPreferences("prism_files", Context.MODE_PRIVATE)
    val receipts = context.getSharedPreferences("prism_pdf_recipes_v1", Context.MODE_PRIVATE)
    val args = buildJsonObject { put("name", "$task.pdf"); put("content", "QA 文档") }
    var receiptKey: String? = null
    fun save() = pdf.call("create_pdf", args, task).getValue("file").jsonObject.also {
        ids.add(it.getValue("fileId").jsonPrimitive.content)
    }
    try {
        val first = save()
        val originalId = first.getValue("fileId").jsonPrimitive.content
        val originalUri = Uri.parse(first.getValue("uri").jsonPrimitive.content)
        val key = receipts.all.entries.single { it.value == originalId }.key
        receiptKey = key
        val raw = checkNotNull(index.getString("file/$originalId", null))
        check(index.edit().remove("file/$originalId").commit())
        check(runCatching { save() }.exceptionOrNull() is ToolProblem)
        check(receipts.getString(key, null) == originalId)
        check(index.edit().putString("file/$originalId", raw).commit())

        val changed = "QA 修改的文件内容".toByteArray()
        checkNotNull(context.contentResolver.openOutputStream(originalUri, "wt")).use { it.write(changed) }
        check(runCatching { save() }.exceptionOrNull() is ToolProblem)
        check(receipts.getString(key, null) == originalId)
        check(checkNotNull(context.contentResolver.openInputStream(originalUri)).use { it.readBytes() }.contentEquals(changed))
        check(context.contentResolver.delete(originalUri, null, null) == 1)
        val replacement = save()
        check(replacement.getValue("uri") != first.getValue("uri"))
        val replacementId = replacement.getValue("fileId").jsonPrimitive.content
        check(receipts.getString(key, null) == replacementId)
        check(files.filesFor(task).map { it.id } == listOf(replacementId))
        check(files.savedArtifacts(task).map { it.id } == listOf(replacementId))
        check(save() == replacement)
    } finally {
        val edit = index.edit().remove("task/$task")
        for (id in ids) edit.remove("file/$id").remove("stage/$id").remove("missing/$id")
        check(edit.commit())
        receiptKey?.let { check(receipts.edit().remove(it).commit()) }
        for (uri in uris) context.contentResolver.delete(uri, null, null)
    }
}
