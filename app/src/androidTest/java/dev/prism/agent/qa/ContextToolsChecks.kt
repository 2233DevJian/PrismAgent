package dev.prism.agent.qa

import android.content.Context
import android.content.ContextWrapper
import dev.prism.agent.AgentContext
import dev.prism.agent.PrismState
import dev.prism.agent.ScreenState
import dev.prism.agent.TaskPhase
import dev.prism.agent.TaskRecord
import dev.prism.agent.str
import dev.prism.agent.tools.ContextTools
import dev.prism.agent.tools.PhoneToolsServer
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*

internal fun verifyContextTools(app: Context): String {
    val prefix = "qa_context_tools_" + UUID.randomUUID() + "_"
    val root = File(app.cacheDir, prefix)
    val prefs = mutableSetOf<String>()
    val isolated = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getSharedPreferences(name: String, mode: Int) =
            app.getSharedPreferences(prefix + name, mode).also { prefs.add(prefix + name) }
    }
    val original = PrismState.changes.value
    check(root.mkdirs())
    try {
        PrismState.update { ScreenState() }
        val saved = TaskRecord("saved", "采购记录", reply = "已选绿色", phase = TaskPhase.COMPLETED)
        PrismState.saveTask(isolated, saved)
        PrismState.saveTask(isolated, saved.copy(id = "archived"))
        PrismState.archive(isolated, "archived", true)
        PrismState.saveTask(isolated, saved.copy(id = "other", agentId = "agent-2"))
        PrismState.saveTask(isolated, saved.copy(id = "temporary", temporary = true))
        val agent = AgentContext(isolated)
        val current = TaskRecord("current", "请记住我喜欢绿色")
        PhoneToolsServer(isolated).use { server ->
            fun begin(task: TaskRecord) {
                PrismState.saveTask(isolated, task)
                server.beginTask(task.id, agentId = task.agentId, waiting = { mode, note, request ->
                    check(mode == "input")
                    PrismState.saveTask(isolated, task.copy(phase = TaskPhase.INPUT, note = note, inputRequest = request))
                })
            }
            fun call(name: String, args: JsonObject = JsonObject(emptyMap())): JsonObject {
                val result = server.localCaller()(name, args)
                check(result["isError"] == JsonPrimitive(false)) { "$name failed" }
                return Json.parseToJsonElement(result.getValue("content").jsonArray.first().jsonObject.str("text")).jsonObject
            }
            fun denied(name: String, args: JsonObject = JsonObject(emptyMap())) {
                check(server.localCaller()(name, args)["isError"] == JsonPrimitive(true)) { "$name should be denied" }
            }
            fun byId(id: String) = buildJsonObject { put("id", id) }

            begin(current)
            denied("recent_chats")
            agent.change("prism", buildJsonObject { put("key", "refHistory"); put("value", true) })
            check(call("recent_chats").getValue("chats").jsonArray.single().jsonObject.str("id") == "saved")
            val hits = call("conversation_search", buildJsonObject { put("query", "绿色") }).getValue("chats").jsonArray
            check(hits.single().jsonObject.str("id") == "saved")
            check("已选绿色" in call("conversation_read", byId("saved")).str("text"))
            for (id in listOf("archived", "other", "temporary", "current")) denied("conversation_read", byId(id))

            val create = buildJsonObject { put("title", "颜色"); put("summary", "绿色"); put("group", "关于你") }
            val stored = call("memory_write", create)
            val id = byId(stored.str("id"))
            check(call("memory_read", id) == stored)
            val edit = JsonObject(create + id + mapOf("version" to stored.getValue("version"), "summary" to JsonPrimitive("蓝色")))
            begin(current.continueWith("继续"))
            denied("memory_write", edit)
            begin(current.continueWith("请更新记忆，我喜欢蓝色"))
            val updated = call("memory_write", edit)
            check(updated.str("summary") == "蓝色" && updated.str("version") != stored.str("version"))
            denied("memory_write", JsonObject(edit + ("summary" to JsonPrimitive("红色"))))

            val delete = current.continueWith("请删除我的颜色记忆")
            begin(delete)
            check(call("memory_delete", id)["furtherActionsAllowed"] == JsonPrimitive(false))
            check(agent.settings("prism").items.single().jsonObject.str("summary") == "蓝色")
            val pending = checkNotNull(PrismState.changes.value.task?.inputRequest)
            check(pending.getValue("removeMemory").jsonObject.str("id") == stored.str("id"))
            denied("memory_write", create)
            ContextTools(isolated, current.id, "prism").confirmRemoval(pending)
            check(agent.settings("prism").items.isEmpty())

            begin(delete.continueWith("整理文件"))
            val args = buildJsonObject {
                putJsonArray("questions") {
                    addJsonObject {
                        put("question", "需要哪些格式？"); put("multiple", true)
                        putJsonArray("options") { add("PDF"); add("Word") }
                    }
                }
            }
            check(call("ask_user", args).str("status") == "input")
            denied("recent_chats")
            // Switch away to exercise the actual history snapshot and deserialization.
            PrismState.saveTask(isolated, saved.copy(id = "next"))
            val paused = PrismState.savedChats(isolated).records().single { it.id == current.id }
            check(paused.phase == TaskPhase.INPUT && paused.inputRequest == args)
            check(paused.continueWith("PDF").inputRequest == null)
        }
        return "OK: scoped history, explicit memory writes, confirmed deletion, saved questions and paused tools. Catalog size: " +
            dev.prism.agent.tools.phoneToolNames.size
    } finally {
        PrismState.update { original }
        prefs.forEach { app.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}
