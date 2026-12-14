package dev.prism.agent.tools

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SystemToolsTest {
    @Test fun webLinksRetainEncodedQueryAndRequireWebSchemeAndHost() {
        assertEquals("https://example.org/path?a=x%26y#here", webAddress("https://example.org/path?a=x%26y#here"))
        assertEquals("https://example.org/%E7%94%B2", webAddress("HTTPS://example.org/甲"))
        listOf("javascript:alert(1)", "file:///a", "intent://example.org", "https:example.org",
            "https://example.org@elsewhere.org", "https://example.org\\other", "https://example.org:99999").forEach {
            assertThrows(ToolProblem::class.java) { webAddress(it) }
        }
    }

    @Test fun formRecipientsStaySingleAndPhoneNumbersExcludeDialCommands() {
        assertEquals("+16505550101", dialNumber("+1 (650) 555-0101"))
        assertEquals("dev+android@example.org", mailRecipient(" dev+android@example.org "))
        listOf("*123#", "+1;22", "12,34", "abc").forEach {
            assertThrows(ToolProblem::class.java) { dialNumber(it) }
        }
        listOf("a@b?cc=c@d", "a@b,c@d", "a@b\r\ncc:c@d", "no-at-sign").forEach {
            assertThrows(ToolProblem::class.java) { mailRecipient(it) }
        }
    }

    @Test fun integerValidationPrecedesConversionToAndroidInt() {
        fun input(value: JsonPrimitive) = buildJsonObject { put("hour", value) }
        assertEquals(23, input(JsonPrimitive(23)).toolInt("hour", 0..23))
        listOf(JsonPrimitive(24), JsonPrimitive(-1), JsonPrimitive(Long.MAX_VALUE), JsonPrimitive("12")).forEach {
            assertThrows(ToolProblem::class.java) { input(it).toolInt("hour", 0..23) }
        }
    }

    @Test fun catalogDistinguishesRequiredAndOptionalFormFields() {
        val definitions = SystemTools.definitions
        val byName = definitions.associateBy { it.getValue("name").jsonPrimitive.content }
        assertEquals(definitions.size, byName.size)
        fun required(name: String) = byName.getValue(name).getValue("inputSchema").jsonObject
            .getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("number"), required("compose_sms"))
        assertEquals(setOf("to"), required("compose_email"))
        assertEquals(setOf("name"), required("compose_contact"))
        assertEquals(setOf("hour", "minute"), required("request_alarm"))
        assertEquals(setOf("seconds"), required("request_timer"))
        assertEquals(setOf("query"), required("find_contacts"))
        assertEquals(setOf("stream", "level"), required("set_volume"))
        assertEquals(setOf("query"), required("search_web"))
        assertEquals(setOf("key", "postTimeMillis"), required("dismiss_notification"))
        assertEquals(emptySet<String>(), required("get_current_location"))
        assertEquals(emptySet<String>(), required("list_active_notifications"))
    }

    @Test fun notificationReferenceIsOpaqueAndDoesNotMatchNewerPost() {
        val raw = "0|dev.example|42|personal-contact-name|12345"
        val key = notificationKey(raw)
        assertEquals(43, key.length)
        assertFalse(key.contains("personal"))
        assertTrue(sameNotification(raw, 100L, key, 100L))
        assertFalse(sameNotification(raw, 101L, key, 100L))
        assertFalse(sameNotification(raw + "2", 100L, key, 100L))
    }

    @Test fun staleOrInvalidElapsedLocationTimesAreRejected() {
        val now = 150_000_000_000L
        assertEquals(1000L, recentLocationAge(now, now - 1_000_000_000L))
        assertNull(recentLocationAge(now, now + 1L))
        assertNull(recentLocationAge(now, 0L))
        assertNull(recentLocationAge(now, now - 121_000_000_000L))
    }
}
