package dev.prism.agent.tools

import java.time.LocalDate
import java.time.Instant
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CalendarToolsTest {
    private val today = LocalDate.parse("2026-11-29")
    private val owned = SelectedCalendarEvent("还书", "prism://reminders/0123", 7, true, false, true)

    @Test fun titleOnlySearchFindsOlderEventsWithoutImposingDateWindow() {
        val query = CalendarSearch.parse(buildJsonObject { put("title", "还书") }, today)
        assertNull(query.from)
        assertNull(query.until)
        assertEquals("还书", query.title)
        assertEquals("%100\\%\\_C\\\\%", calendarTitlePattern("100%_C\\"))
    }

    @Test fun dateSearchInterpretsLocalDatesAsBoundedHalfOpenRanges() {
        val defaults = CalendarSearch.parse(buildJsonObject { }, today)
        assertEquals(today, defaults.from)
        assertEquals(today.plusDays(30), defaults.until)
        val ending = CalendarSearch.parse(buildJsonObject { put("to", "2026-12-01") }, today)
        assertEquals(LocalDate.parse("2026-11-01"), ending.from)
        val day = CalendarSearch.parse(buildJsonObject {
            put("from", "2026-11-29")
            put("to", "2026-11-30")
            put("limit", 1)
        }, today)
        assertEquals(1L, day.until!!.toEpochDay() - day.from!!.toEpochDay())
        assertEquals(1, day.limit)
    }

    @Test fun rejectsInvalidRangesLimitsAndArguments() {
        val bad = listOf(
            buildJsonObject { put("from", "2026-02-29") },
            buildJsonObject { put("from", "2026-01-01"); put("to", "2026-01-01") },
            buildJsonObject { put("from", "2026-01-01"); put("to", "2028-01-01") },
            buildJsonObject { put("limit", 51) }, buildJsonObject { put("limit", "5") },
            buildJsonObject { put("description", "不应检索描述") }
        )
        bad.forEach { assertThrows(ToolProblem::class.java) { CalendarSearch.parse(it, today) } }
    }

    @Test fun requiresExactTitlePrivateIndexSingleEventAndWritableCalendar() {
        for (row in listOf(owned.copy(title = "还书 "), owned.copy(recordedHere = false),
                owned.copy(recurs = true), owned.copy(writable = false))) {
            assertThrows(ToolProblem::class.java) {
                deleteSelectedEvent("还书", { row }) { error("unexpected delete") }
            }
        }
    }

    @Test fun deleteVerifiesAbsenceAndRetryDoesNotWriteAgain() {
        var current: SelectedCalendarEvent? = owned
        var deletes = 0
        fun delete() = deleteSelectedEvent("还书", { current }) {
            current = null
            deletes++
            1
        }
        assertEquals("deleted", delete())
        assertEquals("already_absent", delete())
        assertEquals(1, deletes)
    }

    @Test fun compareAndDeleteRaceMustBeVerifiedByReadingTheIdAgain() {
        var current: SelectedCalendarEvent? = owned
        assertThrows(ToolProblem::class.java) {
            deleteSelectedEvent("还书", { current }) { current = owned.copy(title = "开会"); 0 }
        }
        current = owned
        assertEquals("already_absent", deleteSelectedEvent("还书", { current }) { current = null; 0 })
        assertThrows(ToolProblem::class.java) {
            deleteSelectedEvent("还书", { owned }) { 1 }
        }
    }

    private val stored = StoredReminder(42,7,"日历","还书",Instant.parse("2026-12-01T01:00:00Z"),
        Instant.parse("2026-12-01T01:30:00Z"),"Asia/Singapore",listOf(StoredAlarm(10,1),StoredAlarm(120,2)))

    private fun update(vararg fields: Pair<String, JsonElement>) = CalendarUpdate(buildJsonObject {
        put("eventId",42); put("expectedTitle","还书")
        for ((key,value) in fields) put(key,value)
    })

    @Test fun movesWithOriginalDurationAndPreservesOtherReminderMethods() {
        val request = update("start" to JsonPrimitive("2026-12-02T09:00:00+08:00"),
            "newTitle" to JsonPrimitive("还资料"),"minutesBefore" to JsonPrimitive(30))
        val actual = request.desired(stored) { error("unexpected insert") }
        assertEquals("还资料",actual.title)
        assertEquals(Instant.parse("2026-12-02T01:00:00Z"),actual.start)
        assertEquals(Instant.parse("2026-12-02T01:30:00Z"),actual.end)
        assertEquals(setOf(StoredAlarm(30,1),StoredAlarm(120,2)),actual.alarms.toSet())
        val zone = update("timeZone" to JsonPrimitive("Europe/Paris")).desired(stored) { error("unexpected insert") }
        assertEquals(stored.start,zone.start); assertEquals(stored.end,zone.end)
        assertEquals("Europe/Paris",zone.zone)
    }

    @Test fun removingOneNotificationAndCreatingOneNeverDropsOtherRows() {
        val multiple = stored.copy(alarms = stored.alarms + StoredAlarm(60,0))
        assertThrows(ToolProblem::class.java) { update("minutesBefore" to JsonNull).desired(multiple) { 0 } }
        val remaining = update("minutesBefore" to JsonNull,"currentMinutesBefore" to JsonPrimitive(10)).desired(multiple) { 0 }
        assertEquals(listOf(StoredAlarm(120,2),StoredAlarm(60,0)),remaining.alarms)
        val emailOnly = stored.copy(alarms = listOf(StoredAlarm(120,2)))
        val created = update("minutesBefore" to JsonPrimitive(0)).desired(emailOnly) { 0 }
        assertEquals(listOf(StoredAlarm(120,2),StoredAlarm(0,0)),created.alarms)
        assertThrows(ToolProblem::class.java) {
            update("minutesBefore" to JsonPrimitive(10),"currentMinutesBefore" to JsonPrimitive(15)).desired(stored) { 0 }
        }
    }

    @Test fun retryFollowingRenameVerifiesExactRequestAndCurrentStateBeforeAccepting() {
        var state = CalendarEditState(owned,stored)
        var receipt: String? = null
        var writes = 0
        fun run(req: CalendarUpdate) = updateSelectedReminder(req,{ state },{ receipt },{ receipt = it },{ 1 }) { before,target ->
            writes++
            state = CalendarEditState(before.selected.copy(title = target.title),target)
            throw IllegalStateException("reply lost")
        }
        val change = update("newTitle" to JsonPrimitive("归还图书"),"minutesBefore" to JsonPrimitive(2))
        assertEquals("updated",run(change).second)
        assertEquals("already_applied",run(change).second)
        assertEquals(1,writes)
        assertThrows(ToolProblem::class.java) { run(update("newTitle" to JsonPrimitive("归还图书"),"minutesBefore" to JsonPrimitive(3))) }
        state = state.copy(stored = state.stored.copy(start = state.stored.start.plusSeconds(60)))
        assertThrows(ToolProblem::class.java) { run(change) }
        assertEquals(1,writes)
    }

    @Test fun unverifiedWriteFailureAndInvalidEditingArgumentsAreReported() {
        val state = CalendarEditState(owned,stored)
        val req = update("newTitle" to JsonPrimitive("新标题"))
        assertThrows(ToolProblem::class.java) {
            updateSelectedReminder(req,{ state },{ null },{},{ 0 }) { _,_ -> Unit }
        }
        assertThrows(ToolProblem::class.java) { update() }
        assertThrows(ToolProblem::class.java) { update("currentMinutesBefore" to JsonPrimitive(1)) }
        assertThrows(ToolProblem::class.java) { update("start" to JsonPrimitive("2026-12-01T02:00:00Z")).desired(stored) { 0 } }
        assertThrows(ToolProblem::class.java) { update("end" to JsonPrimitive("2026-12-01T08:00:00+08:00")).desired(stored) { 0 } }
    }

    @Test fun nativeEditorCanOpenWritableNonPrismSeriesButRejectsReadOnlyOrChangedItems() {
        val external = owned.copy(recordedHere = false, recurs = true)
        selectCalendarEditor("还书",external)
        for (candidate in listOf(null,external.copy(title = "另一个事件"),external.copy(writable = false),external.copy(editorAllowed = false)))
            assertThrows(ToolProblem::class.java) { selectCalendarEditor("还书",candidate) }
    }
}
