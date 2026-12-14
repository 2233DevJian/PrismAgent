package dev.prism.agent

import dev.prism.agent.tools.PrismFile
import java.io.OutputStream
import java.io.Writer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.*

/** Export the same retained conversations as the history view, never account or session state. */
internal object ChatExport {
    private val readableJson = Json { prettyPrint = true }
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")

    private fun path(index: Int) = "chats/${(index + 1).toString().padStart(6, '0')}.md"

    fun write(output: OutputStream, saved: SavedChats, filesFor: (String) -> List<PrismFile>): Int {
        // Stream one conversation at a time. Both passes see the same snapshot, even if a
        // running task receives another reply or an archive entry changes during export.
        val files = mutableListOf<List<PrismFile>?>()
        ZipOutputStream(output.buffered()).use { zip ->
            val writer = zip.bufferedWriter(Charsets.UTF_8)
            zip.putNextEntry(ZipEntry("chats.json"))
            writer.write("{\n\"format\":\"prism-chats\",\"version\":1,\"exportedAt\":${System.currentTimeMillis()},\n\"conversations\":[\n")
            saved.records().forEachIndexed { index, task ->
                // A missing attachment index must not prevent recovery of the conversation.
                val linked = try { filesFor(task.id) } catch (_: Exception) { null }
                files.add(linked)
                if (index != 0) writer.write(",\n")
                val record = task.exportRecord(path(index), task.id in saved.archived, linked)
                writer.write(readableJson.encodeToString(JsonObject.serializer(), record))
            }
            writer.write("\n]}\n")
            writer.flush()
            zip.closeEntry()

            saved.records().forEachIndexed { index, task ->
                zip.putNextEntry(ZipEntry(path(index)))
                writer.markdown(task, task.id in saved.archived, files[index])
                writer.flush()
                zip.closeEntry()
            }
        }
        return files.size
    }

    private fun TaskRecord.turns(): List<ChatTurn> {
        val turns = previousTurns + currentTurn().copy(output = reply)
        return turns.mapIndexed { index, turn ->
            val first = index == 0 && attempt <= turns.size && turn.input.isEmpty()
            turn.copy(input = if (first) prompt else turn.input, apiRoute = "")
        }
    }

    private fun TaskRecord.exportRecord(markdown: String, archived: Boolean, files: List<PrismFile>?) = buildJsonObject {
        put("id", id); put("agentId", agentId); put("archived", archived)
        put("markdown", markdown); put("prompt", prompt); put("phase", phase.name)
        put("startedAt", startedAt); put("progressAt", progressAt); put("attempt", attempt)
        put("effort", effort); put("firstTextAt", firstTextAt); put("lastToolStep", lastToolStep)
        if (eventId > 0) put("eventId", eventId)
        chatSystemPrompt?.let { put("chatSystemPrompt", it) }
        if (initialPresets.isNotEmpty()) put("initialPresets", initialPresets)
        nextModel?.let { putJsonObject("nextModel") { put("provider", it.provider); put("model", it.model) } }
        put("turns", JsonArray(turns().map(ChatTurn::json)))
        usage.usageCounters()?.let { put("usage", it) }
        put("tokenDays", activityDays().daysJson())
        if (files == null) put("filesUnavailable", true)
        else putJsonArray("files") {
            for (file in files) add(JsonObject(file.json() - "uri" - "path"))
        }
    }

    private fun Writer.markdown(task: TaskRecord, archived: Boolean, files: List<PrismFile>?) {
        write("# Prism 对话\n\n")
        if (task.startedAt > 0) write(date.format(Instant.ofEpochMilli(task.startedAt).atZone(ZoneId.systemDefault())) + " · ")
        write(task.phase.label + (if (archived) " · 已归档" else "") + "\n\n")
        val turns = task.turns()
        val first = (task.attempt - turns.size + 1).coerceAtLeast(1)
        if (first > 1 || turns.first().input != task.prompt) write("## 原始请求\n\n${task.prompt}\n\n")
        for ((index, turn) in turns.withIndex()) {
            write("## 第 ${first + index} 轮\n\n")
            if (turn.input.isNotEmpty()) write("### 用户\n\n${turn.input}\n\n")
            val model = if (turn.modelKnown && turn.model.isNotEmpty()) " · ${turn.model}" else ""
            write("### Prism$model\n\n")
            var from = 0
            for (to in turn.replyBreaks + turn.output.length) {
                if (to <= from || to > turn.output.length) continue
                write(turn.output, from, to - from)
                write("\n\n")
                from = to
            }
            if (turn.note.isNotEmpty() && turn.note != turn.output) write("**任务进展**\n\n${turn.note}\n\n")
            if (!turn.steps.isNullOrEmpty()) {
                write("**工具调用**\n\n")
                for (step in turn.steps) write("- ${step.tool} · ${step.label}${if (step.ok) "" else "（失败）"}\n")
                write("\n")
            }
        }
        if (files == null) write("文件索引暂时无法读取。\n")
        else if (files.isNotEmpty()) {
            write("## 关联文件\n\n")
            for (file in files) write("- ${if (file.isArtifact) "产物" else "附件"} · ${file.name}\n")
        }
    }
}
