package dev.prism.agent.qa

import android.content.Context
import android.content.ContextWrapper
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.tools.PhoneToolsServer
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*

internal fun verifySkillCreator(app: Context): String {
    val scope = "qa_" + UUID.randomUUID()
    val root = File(app.cacheDir, scope)
    val prefs = mutableSetOf<String>()
    val isolated = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = root
        override fun getSharedPreferences(name: String, mode: Int) =
            app.getSharedPreferences(scope + name, mode).also { prefs.add(scope + name) }
    }
    val home = File(root, "linux/home")
    check(home.mkdirs())
    try {
        PhoneToolsServer(isolated).use { server ->
            server.beginTask(scope)
            val invoke = server.localCaller()
            fun call(tool: String, args: JsonObject): JsonObject {
                val result = invoke(tool, args)
                check(result["isError"] == JsonPrimitive(false)) { "Failed: $tool" }
                return Json.parseToJsonElement(result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content).jsonObject
            }
            val source = buildJsonObject { put("name", "my-receipt"); put("description", "整理笔记"); put("body", "核对日期。") }
            val read = buildJsonObject { put("name", "my-receipt") }
            val receipt = call("save_skill", source)
            check(receipt["verified"] == JsonPrimitive(true))
            val previous = call("read_skill", read)
            val file = File(home, ".agents/skills/my-receipt/SKILL.md")
            check(previous["sha256"] == receipt["sha256"] && file.readText() == previous["instructions"]!!.jsonPrimitive.content)
            val book = SkillBook(isolated)
            book.setEnabled("my-receipt", false)
            val edit = JsonObject(source + mapOf("body" to JsonPrimitive("核对标题。"), "expectedSha256" to previous.getValue("sha256")))
            check(call("save_skill", edit)["enabled"] == JsonPrimitive(false) && !file.exists())
            check(invoke("read_skill", read)["isError"] == JsonPrimitive(true))
            val revised = call("read_skill", JsonObject(read + ("includeDisabled" to JsonPrimitive(true))))
            check(revised["sha256"] != receipt["sha256"])
            val stale = JsonObject(edit + ("body" to JsonPrimitive("旧版重试。")))
            check(invoke("save_skill", stale)["isError"] == JsonPrimitive(true))
            book.setEnabled("my-receipt", true)
            check(file.readText() == revised["instructions"]!!.jsonPrimitive.content)
        }
        return "OK: verified save, update, stale edit, disabled skill and guest sync"
    } finally {
        prefs.forEach { app.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}
