package dev.prism.agent.tools

import android.app.usage.UsageEvents.Event
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DeviceUtilitiesTest {
    private val now = Instant.parse("2026-01-04T16:00:00Z")

    @Test fun timeFieldsUseTheSameInstantAcrossLocalMidnight() {
        val data = deviceTimeInfo(buildJsonObject { put("timeZone", "Asia/Shanghai") }, now)
        assertEquals("2026-01-05", data["date"]!!.jsonPrimitive.content)
        assertEquals("00:00:00", data["time"]!!.jsonPrimitive.content)
        assertEquals(1, data["weekdayIndex"]!!.jsonPrimitive.int)
        assertEquals(now.toEpochMilli(), data["timestampMs"]!!.jsonPrimitive.long)
        assertTrue(data["deviceTime"]!!.jsonPrimitive.content.endsWith("+08:00"))
        assertThrows(ToolProblem::class.java) {
            deviceTimeInfo(buildJsonObject { put("timeZone", "bad/zone") }, now)
        }
    }

    @Test fun usageRangeHonorsOffsetsAndPhoneMidnightAndRejectsInvalidRanges() {
        val zone = ZoneId.of("Asia/Shanghai")
        val expected = UsageWindow(now.toEpochMilli() - 86_400_000L, now.toEpochMilli(), 10)
        for (raw in listOf("2026-01-04", "2026-01-04T00:00", "2026-01-03T16:00:00Z", expected.begin.toString())) {
            assertEquals(expected, UsageWindow.parse(buildJsonObject { put("begin", raw) }, zone, now))
        }
        val today = UsageWindow.parse(buildJsonObject {}, zone, now.plusSeconds(60))
        assertEquals(now.toEpochMilli(), today.begin)
        for (raw in listOf("2025-01-01", "2026-01-06", "2026-02-31")) {
            assertThrows(ToolProblem::class.java) { UsageWindow.parse(buildJsonObject { put("begin", raw) }, zone, now) }
        }
    }

    @Test fun screenTimeClipsAndExcludesLocksHomesAndStaleActivityStops() {
        val usage = ScreenUsage(UsageWindow(10,80,10), setOf("home"))
        fun event(type:Int, at:Long, app:String?=null, screen:String?=null) =
            usage.observe(type,at,app,screen)
        event(Event.ACTIVITY_RESUMED,2,"a","list")
        event(Event.ACTIVITY_RESUMED,15,"a","chat")
        event(Event.ACTIVITY_STOPPED,16,"a","list")
        event(Event.ACTIVITY_RESUMED,20,"home")
        event(Event.ACTIVITY_RESUMED,25,"b")
        event(Event.ACTIVITY_PAUSED,26,"a","chat")
        event(Event.SCREEN_NON_INTERACTIVE,30)
        event(Event.KEYGUARD_SHOWN,31)
        event(Event.SCREEN_INTERACTIVE,40)
        event(Event.KEYGUARD_HIDDEN,42)
        event(Event.DEVICE_SHUTDOWN,47)
        event(Event.DEVICE_STARTUP,70)
        event(Event.ACTIVITY_RESUMED,75,"a","list")
        assertEquals(mapOf("a" to 15L, "b" to 10L), usage.finish())
    }

    @Test fun longSpeechSplitsWithinEngineLimitWithoutBreakingSurrogatePairs() {
        val text = "好消息。不需额外调整😀，继续即可。"
        val chunks = speechChunks(text,7)
        assertEquals(text,chunks.joinToString(""))
        assertEquals("好消息。",chunks.first())
        assertTrue(chunks.all { it.length <= 7 && !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
    }
}
