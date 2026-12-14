package dev.prism.agent.qa

import android.content.Context
import android.content.ContextWrapper
import dev.prism.agent.AgentContext
import dev.prism.agent.str
import java.util.UUID
import kotlinx.serialization.json.*

internal fun verifyAgentContext(app: Context): String {
    val name = "qa_context_" + UUID.randomUUID()
    val isolated = object : ContextWrapper(app) {
        override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode)
    }
    fun field(key: String, value: Boolean) = buildJsonObject { put("key", key); put("value", value) }
    fun memory(shared: Boolean, text: String) = buildJsonObject {
        put("key", "items"); put("group", "话题"); put("title", text); put("summary", text); put("shared", shared)
    }
    try {
        val store = AgentContext(isolated)
        store.change("prism", memory(false, "private A"))
        store.change("agent-2", memory(false, "private B"))
        store.change("prism", field("globalShare", true))
        check(store.settings("prism").items.isEmpty())
        store.change("prism", memory(true, "published"))
        check(runCatching { store.change("prism", memory(false, "stale edit")) }.isFailure)
        store.change("agent-2", field("globalShare", true))
        val shared = AgentContext(isolated).settings("agent-2").items.single().jsonObject
        check(shared.str("title") == "published")
        val edit = JsonObject(memory(true, "edited") + ("entryId" to shared.getValue("id")))
        store.change("agent-2", edit)
        check(store.settings("prism").items.single().jsonObject.str("title") == "edited")
        store.change("agent-2", JsonObject(edit + ("remove" to JsonPrimitive(true))))
        check(store.settings("prism").items.isEmpty())
        store.change("agent-2", field("globalShare", false))
        store.change("prism", field("globalShare", false))
        check(store.settings("prism").items.single().jsonObject.str("title") == "private A")
        check(store.settings("agent-2").items.single().jsonObject.str("title") == "private B")
        return "OK: private and shared memories, persisted edits, stale scope rejection, deletion"
    } finally { app.deleteSharedPreferences(name) }
}
