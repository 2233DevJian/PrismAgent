package dev.prism.agent

import dev.prism.agent.session.ReplyOutput
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AgentContextTest {
    private val task = TaskRecord("current", "test", agentId = "agent-2")
    private fun rule(direction: String, pattern: String, replacement: String) = buildJsonObject {
        put("direction", direction); put("pattern", pattern); put("replacement", replacement)
    }

    @Test fun promptOverrideCanBeEmptyAndOnlyAffectsItsOwnConversationWhenEnabled() {
        val s = AgentContextSettings(systemPrompt = "profile words", perChatPrompt = true)
        assertTrue(s.instructions(task).contains("profile words"))
        assertTrue(s.instructions(task.copy(chatSystemPrompt = "override")).contains("override"))
        assertEquals("", s.instructions(task.copy(chatSystemPrompt = "")))
        assertTrue(s.copy(perChatPrompt = false).instructions(task.copy(chatSystemPrompt = "")).contains("profile words"))
    }

    @Test fun recentContextIncludesOnlyOtherVisibleRecordsFromSameProfile() {
        fun row(id: String, agent: String, archived: Boolean = false, temporary: Boolean = false) = buildJsonObject {
            put("id", id); put("agentId", agent); put("archived", archived); put("temporary", temporary)
            put("title", "record/$id"); put("summary", "some text")
        }
        val rows = JsonArray(listOf(row("other", "prism"), row("private", task.agentId, temporary = true),
            row("current", task.agentId), row("archived", task.agentId, archived = true)) +
            (1..4).map { row("valid$it", task.agentId) })
        val settings = AgentContextSettings(globalShare = true, refHistory = true)
        val received = settings.background(task, false) { rows }
        for (id in listOf("other", "private", "current", "archived", "valid4")) assertFalse(received.contains("record/$id"))
        for (i in 1..3) assertTrue(received.contains("record/valid$i"))
    }

    @Test fun temporaryAndDisabledMemorySkipBothRecallAndHistoryReads() {
        val s = AgentContextSettings(refHistory = true,
            presets = JsonArray(listOf(buildJsonObject { put("role", "user"); put("text", "preset content") })),
            items = JsonArray(listOf(buildJsonObject { put("title", "only personal facts") })))
        val temp = s.copy(presets = JsonArray(emptyList())).background(task.copy(temporary = true, initialPresets = s.presets),
            true) { error("temporary history read") }
        assertTrue(temp.contains("preset content")); assertFalse(temp.contains("only personal facts"))
        assertEquals("", s.copy(enabled = false).background(task, false) { error("disabled history read") })
    }

    @Test fun archivedConversationRestoresItsOwnInitialMessagesAndEmptyOverride() {
        val rows = JsonArray(listOf(buildJsonObject { put("id", "private-row-id"); put("role", "assistant"); put("text", "first") }))
        val record = requireNotNull(PrismState.restoredTask(buildJsonObject {
            put("id", "saved"); put("prompt", "hello"); put("agentId", "agent-2")
            put("initialPresets", rows.toString()); put("chatSystemPrompt", "")
        }))
        assertEquals("", record.chatSystemPrompt)
        assertEquals(rows, record.continueWith("again").initialPresets)
        val restored = AgentContextSettings().background(record, true) { error("history lookup disabled") }
        assertTrue(restored.contains("first")); assertFalse(restored.contains("private-row-id"))
    }

    @Test fun receiveFilterSpansDeltasAndPreservesMessageBoundariesAndLiteralReplacement() {
        val replacement = """$1"""
        val rules = MessageRules(JsonArray(listOf(rule("receive", "SECRET[0-9]+", replacement),
            rule("send", "out", "changed"))))
        val results = mutableListOf<String>()
        val filtered = FilteredReply(rules, object : ReplyOutput {
            override fun invoke(text: String) { results += "first $text" }
            override fun newMessage(text: String) { results += "next $text" }
        })
        assertEquals("changed SECRET9", rules.transform("out SECRET9", "send"))
        filtered("out SEC"); filtered("RET5")
        assertTrue(results.isEmpty())
        filtered.newMessage("SE"); filtered("CRET9"); filtered.flush()
        assertEquals(listOf("first out $replacement", "next $replacement"), results)
    }

    @Test fun filterRejectsUnsupportedPatternsAndOversizedExpansions() {
        for (pattern in listOf("(secret)\\1", "a{999}")) {
            assertThrows(IllegalArgumentException::class.java) { compileMessagePattern(pattern) }
        }
        val rules = MessageRules(JsonArray(listOf(rule("both", "x", "y".repeat(256)))))
        assertTrue(runCatching { rules.transform("x".repeat(2000), "send") }.isFailure)
        assertTrue(rules.transform("x".repeat(2000), "receive").length <= 48_001)
    }

    @Test fun damagedPreferencesAndOldRulesAreIsolated() {
        for (value in listOf(null, true, "{", "{}")) assertTrue(contextRows(value).isEmpty())
        val good = rule("send", "hello", "world")
        val rows = contextRows(JsonArray(listOf(JsonNull, rule("both", "[", ""), good)).toString())
        assertEquals(2, rows.size)
        for (value in listOf(true, "{", "{}", rows.toString())) {
            assertThrows(IllegalStateException::class.java) { storedMessageRules(value) }
        }
        assertEquals("world", storedMessageRules(JsonArray(listOf(good)).toString()).transform("hello", "send"))
    }
}
