package dev.prism.agent

import dev.prism.agent.tools.PrismFile
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChatExportTest {
    private fun unzip(bytes: ByteArray) = ZipInputStream(bytes.inputStream()).use { input ->
        buildMap {
            while (true) {
                val entry = input.nextEntry ?: break
                put(entry.name, input.readBytes().toString(Charsets.UTF_8))
            }
        }
    }

    @Test fun allRetainedChatsRoundTripWithArchiveFlagsAndSafeMarkdownPaths() {
        val archived = buildJsonObject {
            put("id", "../旧记录"); put("prompt", "归档的请求"); put("reply", "旧的答复"); put("finished", true)
        }
        val current = TaskRecord("live", "我的完整问题".repeat(50), provider = "custom", model = "org/a",
            reply = "一条消息另一条", replyBreaks = listOf(4), apiRoute = "private-route", thread = "private-session",
            toolTrace = listOf(ToolStep("read_task_file", "阅读文件", 123)))
            .continueWith("我的追问").copy(reply = "**答案** 📕", nextModel = TaskModel("custom", "org/b", "private-route"))
        val saved = SavedChats(mapOf(
            "history/../旧记录" to archived.toString(), "archived" to setOf("../旧记录"),
            "history/live" to """{"id":"live","prompt":"stale version"}""",
            "history/temp" to """{"id":"temp","prompt":"temporary message","temporary":true}""",
            "unrelated" to "account-secret",
        ), current)
        val bytes = ByteArrayOutputStream()
        val count = ChatExport.write(bytes, saved) { id ->
            if (id != current.id) error("missing file index")
            listOf(PrismFile("file", "文档.txt", "private-uri", "text/plain", true, 123, "digest", "private-path"))
        }
        val entries = unzip(bytes.toByteArray())
        assertEquals(2, count)
        assertEquals(setOf("chats.json", "chats/000001.md", "chats/000002.md"), entries.keys)
        val records = Json.parseToJsonElement(entries.getValue("chats.json")).jsonObject.getValue("conversations").jsonArray
        val active = records[0].jsonObject
        assertEquals(JsonPrimitive(false), active["archived"])
        val turns = active.getValue("turns").jsonArray
        assertEquals(JsonPrimitive(current.prompt), turns[0].jsonObject["input"])
        assertEquals(JsonPrimitive("一条消息另一条"), turns[0].jsonObject["output"])
        assertEquals(JsonPrimitive(current.reply), turns[1].jsonObject["output"])
        val md = entries.getValue(active.getValue("markdown").jsonPrimitive.content)
        for (text in listOf(current.prompt, "一条消息\n\n另一条", "我的追问", current.reply, "read_task_file", "文档.txt"))
            assertTrue(text in md)
        assertEquals(JsonPrimitive(true), records[1].jsonObject["archived"])
        assertEquals(JsonPrimitive(true), records[1].jsonObject["filesUnavailable"])
        assertTrue("已归档" in entries.getValue("chats/000002.md"))
        for (secret in listOf("private-", "account-secret", "stale version", "temporary message"))
            assertFalse(entries.values.any { secret in it })
    }

    @Test fun activeTemporaryChatIsExcludedEvenWhenThereAreNoOtherRecords() {
        val bytes = ByteArrayOutputStream()
        val saved = SavedChats(emptyMap<String, String>(), TaskRecord("temporary", "不要保存", temporary = true))
        assertEquals(0, ChatExport.write(bytes, saved) { emptyList() })
        val json = unzip(bytes.toByteArray()).getValue("chats.json")
        assertTrue(Json.parseToJsonElement(json).jsonObject.getValue("conversations").jsonArray.isEmpty())
    }
}
