package dev.prism.agent.tools

import java.time.Instant
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CalendarReminderTest {
    private val now = Instant.parse("2026-11-29T12:00:00Z")
    private fun input(start: String = "2026-12-01T09:00:00+08:00", minutes: JsonElement = JsonPrimitive(5)) =
        buildJsonObject {
            put("title", "交作业")
            put("start", start)
            put("end", "2026-12-01T09:30:00+08:00")
            put("timeZone", "Asia/Singapore")
            put("minutesBefore", minutes)
        }

    private class Rows : ReminderRows {
        var permitted = true
        var writable = true
        var lostReply = false
        val events = mutableMapOf<String, StoredReminder>()
        val recorded = mutableMapOf<String, Long>()
        var inserts = 0
        override fun authorize(write: Boolean) {
            if (!permitted) throw ToolProblem("缺少日历权限")
        }
        override fun knownId(marker: String) = recorded[marker] ?: events[marker]?.id
        override fun remember(marker: String, id: Long) { recorded[marker] = id }
        override fun read(id: Long, marker: String?) = events.entries.singleOrNull {
            it.value.id == id && (marker == null || it.key == marker)
        }?.value ?: throw ToolProblem("记录已删除")
        override fun insert(marker: String, request: ReminderRequest): Long {
            if (!writable) throw ToolProblem("没有可写日历")
            inserts++
            val id = inserts.toLong()
            events[marker] = StoredReminder(id, 12, "我的日历", request.title, request.start,
                request.end, request.zone.id, listOf(StoredAlarm(request.minutes, 1)))
            if (lostReply) throw IllegalStateException("reply lost after commit")
            return id
        }
    }

    @Test fun retryAfterLostReplyAndRestartReturnsSameProviderRowEvenAfterDueDate() {
        val rows = Rows().apply { lostReply = true }
        val request = ReminderRequest.parse(input())
        val first = ReminderWriter(rows).create("task", request, now)
        rows.recorded.clear() // Simulate termination before the local journal commit.
        val second = ReminderWriter(rows).create("task", request, now.plusSeconds(900_000))
        assertEquals(first, second)
        assertEquals(1, rows.inserts)
    }

    @Test fun reusedOperationKeyCannotReplaceAnotherTimeOrReminder() {
        val rows = Rows()
        val request = ReminderRequest.parse(input())
        val writer = ReminderWriter(rows)
        writer.create("task", request, now)
        assertThrows(ToolProblem::class.java) { writer.create("task", request.copy(minutes = 1), now) }
        assertEquals(1, rows.inserts)
        assertEquals(2L, writer.create("another-task", request, now).id)
    }

    @Test fun aMissingReminderOrDeletedEventNeverCreatesAnAdditionalEvent() {
        val rows = Rows()
        val request = ReminderRequest.parse(input())
        val writer = ReminderWriter(rows)
        val event = writer.create("task", request, now)
        val marker = rows.events.keys.single()
        rows.events[marker] = event.copy(alarms = emptyList())
        assertThrows(ToolProblem::class.java) { writer.create("task", request, now) }
        rows.events.clear()
        assertThrows(ToolProblem::class.java) { writer.create("task", request, now) }
        assertEquals(1, rows.inserts)
    }

    @Test fun requiresPermissionsAndWritableCalendarAndFutureReminderBeforeWriting() {
        val rows = Rows()
        val request = ReminderRequest.parse(input())
        val writer = ReminderWriter(rows)
        rows.permitted = false
        assertThrows(ToolProblem::class.java) { writer.create("task", request, now) }
        rows.permitted = true
        rows.writable = false
        assertThrows(ToolProblem::class.java) { writer.create("task", request, now) }
        rows.writable = true
        assertThrows(ToolProblem::class.java) { writer.create("task", request, request.start.minusSeconds(30)) }
        assertEquals(0, rows.inserts)
    }

    @Test fun rejectsOffsetMismatchMissingOffsetEndBeforeStartAndInvalidReminderTypes() {
        for (start in listOf("2026-12-01T09:00:00Z", "2026-12-01T09:00", "tomorrow", "2026-12-01T10:00:00+08:00")) {
            assertThrows(ToolProblem::class.java) { ReminderRequest.parse(input(start)) }
        }
        for (value in listOf(JsonPrimitive("5"), JsonPrimitive(2.5), JsonPrimitive(-1))) {
            assertThrows(ToolProblem::class.java) { ReminderRequest.parse(input(minutes = value)) }
        }
    }

    @Test fun acceptsOnlyADeviceNotificationMethodAndAFreeReminderSlot() {
        assertNull(notificationMethod(0, "0,1"))
        assertNull(notificationMethod(2, "2,3"))
        assertEquals(1, notificationMethod(5, "0,1"))
        assertEquals(0, notificationMethod(1, "0"))
    }

    @Test fun rejectsDstGapButAllowsBothOffsetsInRepeatedHour() {
        fun paris(start: String, end: String) = JsonObject(input().toMutableMap().apply {
            put("timeZone", JsonPrimitive("Europe/Paris"))
            put("start", JsonPrimitive(start))
            put("end", JsonPrimitive(end))
        })
        assertThrows(ToolProblem::class.java) {
            ReminderRequest.parse(paris("2026-03-29T02:10:00+01:00", "2026-03-29T04:00:00+02:00"))
        }
        val repeated = ReminderRequest.parse(paris("2026-10-25T02:30:00+02:00", "2026-10-25T02:30:00+01:00"))
        assertEquals(3600, repeated.end.epochSecond - repeated.start.epochSecond)
    }
}
