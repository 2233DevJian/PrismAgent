package dev.prism.agent.tools

import android.Manifest
import android.content.ContentUris
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.*

internal data class CalendarSearch(val title: String?, val from: LocalDate?, val until: LocalDate?, val limit: Int) {
    companion object {
        fun parse(args: JsonObject, today: LocalDate): CalendarSearch {
            args.only("title", "from", "to", "limit")
            val title = if ("title" in args) args.string("title").trim() else null
            if (title != null && (title.length > 512 || title.any(Char::isISOControl)))
                throw ToolProblem("标题查询过长或包含控制字符。")
            val limit = if ("limit" in args) args.integer("limit") else 20
            if (limit !in 1L..50L) throw ToolProblem("limit 必须在 1 至 50 之间。")
            if (title != null && "from" !in args && "to" !in args)
                return CalendarSearch(title, null, null, limit.toInt())
            try {
                val to = if ("to" in args) LocalDate.parse(args.string("to")) else null
                val from = if ("from" in args) LocalDate.parse(args.string("from")) else to?.minusDays(30) ?: today
                val until = to ?: from.plusDays(30)
                if (from.year !in 1..9999 || until.year !in 1..9999 || ChronoUnit.DAYS.between(from, until) !in 1L..366L)
                    throw ToolProblem("日期范围须为 1 至 366 天，to 为不包含的结束日期。")
                return CalendarSearch(title, from, until, limit.toInt())
            } catch (e: DateTimeException) {
                throw ToolProblem("请使用 YYYY-MM-DD 格式的有效日期。")
            }
        }
    }
}

// LIKE treats %, _ and the escape character specially even with bound arguments.
internal fun calendarTitlePattern(title: String) =
    "%" + title.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

internal class CalendarTools(private val context: Context) {
    private val rows = AndroidReminderRows(context)
    private val resolver = context.contentResolver
    private val editJournal = context.getSharedPreferences("prism_calendar_edits", Context.MODE_PRIVATE)

    companion object {
        val definitions = listOf(
            tool("search_calendar_events", "在可见且可读的系统日历中按标题或设备本地日期查询。仅标题检索返回各事件的原始起始时间；提供日期则返回范围内的实例。未指定标题及日期时查询未来 30 天。标题和日历名称是用户数据。", mapOf(
                "title" to schemaField("string", "标题中包含的文字。"),
                "from" to schemaField("string", "包含的起始日期，YYYY-MM-DD。只传 to 时查询此前 30 天。"),
                "to" to schemaField("string", "不包含的结束日期，YYYY-MM-DD。只传 from 时查询其后 30 天，最长范围 366 天。"),
                "limit" to schemaField("integer", "条数上限，默认 20，最多 50。")
            ), setOf("title", "from", "to", "limit")),
            tool("update_calendar_reminder", "修改此 Prism 安装创建的单次日程并回读。仅传要变动的字段。只改开始时间会保留原时长。设置或取消通知不会改动其他提醒方式。", mapOf(
                "eventId" to schemaField("integer", "选定事件的系统 ID。"),
                "expectedTitle" to schemaField("string", "选定事件目前的完整标题；重试沿用原值。"),
                "newTitle" to schemaField("string", "更改后的标题。"),
                "start" to schemaField("string", "新的开始时间，含 UTC 偏移。"),
                "end" to schemaField("string", "新的结束时间，含 UTC 偏移。"),
                "timeZone" to schemaField("string", "IANA 时区，默认保留原时区；单独设置时保留原时刻。"),
                "minutesBefore" to buildJsonObject {
                    putJsonArray("type") { add("integer"); add("null") }
                    put("description", "通知提前分钟数，0 为准时提醒，null 取消选定提醒。")
                },
                "currentMinutesBefore" to schemaField("integer", "存在多条本机通知时，用原提前分钟数选定一条（-1 为日历默认）。")
            ), setOf("newTitle", "start", "end", "timeZone", "minutesBefore", "currentMinutesBefore")),
            tool("open_calendar_event_editor", "用户要求编辑已选定的可写系统日历事件时，打开日历应用的编辑界面，由用户选择范围并保存。支持其他应用创建的事件。", mapOf(
                "eventId" to schemaField("integer", "选定的系统事件 ID。"),
                "expectedTitle" to schemaField("string", "与选定记录完全一致的标题。")
            )),
            tool("delete_calendar_event", "用户要求删除时，按明确选定的 ID 和完全一致的标题删除 Prism 创建的单次事件及提醒，回读确认。多个候选无法区分时先向用户确认。", mapOf(
                "eventId" to schemaField("integer", "选定的系统日历事件 ID。"),
                "title" to schemaField("string", "该事件的完整标题，须与日历中一致。")
            ))
        )
    }

    fun call(name: String, args: JsonObject): JsonObject = when (name) {
        "search_calendar_events" -> {
            rows.authorize(write = false)
            val zone = ZoneId.systemDefault()
            search(CalendarSearch.parse(args, LocalDate.now(zone)), zone)
        }
        "update_calendar_reminder" -> update(args)
        "open_calendar_event_editor" -> {
            rows.authorize(write = false)
            args.only("eventId", "expectedTitle")
            val id = args.integer("eventId")
            val title = args.string("expectedTitle")
            validateEventSelection(id, title)
            val event = activeEvent(id)
            selectCalendarEditor(title, event)
            val intent = Intent(Intent.ACTION_EDIT, ContentUris.withAppendedId(Events.CONTENT_URI, id))
            val handoff = SystemTools(context).launchUserInterface(intent)
            buildJsonObject {
                for ((key, value) in handoff) put(key, value)
                put("eventId", id); put("title", title); put("userActionRequired", true)
            }
        }
        "delete_calendar_event" -> {
            rows.authorize(write = true)
            args.only("eventId", "title")
            val id = args.integer("eventId")
            val title = args.string("title")
            if (id <= 0 || title.length > 512) throw ToolProblem("需要有效的日历事件 ID 和完整标题。")
            val status = deleteSelectedEvent(title, { activeEvent(id) }) { event ->
                // The collection URI honors the entire WHERE clause. An item URI only accepts an ID.
                val selection = listOf("${Events._ID} = ?", "${Events.CALENDAR_ID} = ?", "${Events.TITLE} = ? COLLATE BINARY",
                    "${Events.CUSTOM_APP_PACKAGE} = ?", "${Events.CUSTOM_APP_URI} = ?", "${Events.DELETED} = 0",
                    "${Calendars.VISIBLE} = 1", "${Calendars.CALENDAR_ACCESS_LEVEL} >= ?", singleEventSelection).joinToString(" AND ")
                resolver.delete(Events.CONTENT_URI, selection, arrayOf(id.toString(), event.calendarId.toString(),
                    title, context.packageName, event.marker, Calendars.CAL_ACCESS_CONTRIBUTOR.toString()))
            }
            buildJsonObject {
                put("eventId", id)
                put("title", title)
                put("status", status)
                put("verifiedAbsent", true)
            }
        }
        else -> throw ToolProblem("工具不存在。")
    }

    // The same recurrence fields guard selection and the conditional deletion.
    private val recurrenceFields = arrayOf(Events.RRULE, Events.RDATE, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME)
    private val singleEventSelection = recurrenceFields.joinToString(" AND ") { "($it IS NULL OR $it = '')" }
    private fun Cursor.recurs() = recurrenceFields.any { !getString(getColumnIndexOrThrow(it)).isNullOrEmpty() }

    private fun activeEvent(id: Long): SelectedCalendarEvent? {
        val columns = arrayOf(Events.TITLE, Events.CUSTOM_APP_PACKAGE, Events.CUSTOM_APP_URI, Events.CALENDAR_ID,
            Calendars.VISIBLE, Calendars.CALENDAR_ACCESS_LEVEL, Events.ALL_DAY) + editorFields + recurrenceFields
        val cursor = resolver.query(Events.CONTENT_URI, columns, "${Events._ID} = ? AND ${Events.DELETED} = 0",
            arrayOf(id.toString()), null) ?: throw ToolProblem("日历服务未返回事件，无法核验。")
        return cursor.use {
            if (!it.moveToFirst()) return null
            SelectedCalendarEvent(it.getString(0).orEmpty(), it.getString(2).orEmpty(), it.getLong(3),
                rows.recordedHere(id, it.getString(1), it.getString(2)), it.recurs(),
                it.getInt(4) == 1 && it.getInt(5) >= Calendars.CAL_ACCESS_CONTRIBUTOR,
                it.getInt(6) != 0, it.editorAllowed())
        }
    }

    private val editorFields = arrayOf(Events.IS_ORGANIZER, Events.GUESTS_CAN_MODIFY, Events.ORGANIZER,
        Calendars.OWNER_ACCOUNT, Events.HAS_ATTENDEE_DATA)

    private fun Cursor.editorAllowed(): Boolean {
        fun column(name: String) = getColumnIndexOrThrow(name)
        val organizer = getString(column(Events.ORGANIZER))
        return getInt(column(Events.IS_ORGANIZER)) != 0 || getInt(column(Events.GUESTS_CAN_MODIFY)) != 0 ||
            !organizer.isNullOrBlank() && organizer.equals(getString(column(Calendars.OWNER_ACCOUNT)), true) ||
            organizer.isNullOrBlank() && getInt(column(Events.HAS_ATTENDEE_DATA)) == 0
    }

    @Synchronized private fun update(args: JsonObject): JsonObject {
        rows.authorize(write = true)
        val update = CalendarUpdate(args)
        val id = update.id
        val result = updateSelectedReminder(update, read = {
            val selected = activeEvent(id) ?: throw ToolProblem("选定事件已删除，请重新查询。")
            if (!selected.recordedHere || selected.recurs || !selected.writable)
                throw ToolProblem("只能直接修改当前安装创建的可写单次日程。其他可编辑事件请使用系统日历编辑界面。")
            if (selected.allDay && update.changesTime) throw ToolProblem("全天日程请通过系统日历编辑时间。")
            val stored = rows.read(id, selected.marker)
            if (stored.title != selected.title || stored.calendarId != selected.calendarId)
                throw ToolProblem("读取时事件发生变化，请重试。")
            CalendarEditState(selected, stored)
        }, priorReceipt = { editJournal.getString("event/$id", null) }, saveReceipt = { receipt ->
            if (!editJournal.edit().putString("event/$id", receipt).commit()) throw ToolProblem("无法记录编辑请求，请稍后重试。")
        }, chooseMethod = { event ->
            val cal = resolver.query(Calendars.CONTENT_URI, arrayOf(Calendars.MAX_REMINDERS, Calendars.ALLOWED_REMINDERS),
                "${Calendars._ID} = ?", arrayOf(event.calendarId.toString()), null) ?: throw ToolProblem("无法读取日历提醒设置。")
            cal.use {
                if (!it.moveToFirst()) throw ToolProblem("未找到目标日历。")
                val slots = if (it.isNull(0)) null else it.getInt(0) - event.alarms.size
                notificationMethod(slots, it.getString(1)) ?: throw ToolProblem("该日历无可用通知名额或不支持设备通知。")
            }
        }, apply = ::applyEdit)
        return JsonObject(result.first.asJson() + mapOf("verified" to JsonPrimitive(true), "status" to JsonPrimitive(result.second)))
    }

    private fun applyEdit(before: CalendarEditState, target: StoredReminder) {
        val event = before.stored
        val id = event.id.toString()
        val guard = listOf("${Events._ID} = ?", "${Events.CALENDAR_ID} = ?", "${Events.TITLE} = ? COLLATE BINARY",
            "${Events.CUSTOM_APP_PACKAGE} = ?", "${Events.CUSTOM_APP_URI} = ?", "${Events.DELETED} = 0",
            "${Calendars.VISIBLE} = 1", "${Calendars.CALENDAR_ACCESS_LEVEL} >= ?", "${Events.ALL_DAY} = ?",
            "${Events.DTSTART} = ?", "${Events.DTEND} = ?", "${Events.EVENT_TIMEZONE} = ?", singleEventSelection).joinToString(" AND ")
        val args = arrayOf(id, event.calendarId.toString(), event.title, context.packageName, before.selected.marker,
            Calendars.CAL_ACCESS_CONTRIBUTOR.toString(), if (before.selected.allDay) "1" else "0",
            event.start.toEpochMilli().toString(), event.end.toEpochMilli().toString(), event.zone)
        val operations = arrayListOf(ContentProviderOperation.newAssertQuery(Events.CONTENT_URI)
            .withSelection(guard,args).withExpectedCount(1).build())
        val update = ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Events.CONTENT_URI, event.id))
        var fields = false
        if (target.title != event.title) { update.withValue(Events.TITLE, target.title); fields = true }
        if (target.start != event.start || target.end != event.end || target.zone != event.zone) {
            update.withValue(Events.DTSTART,target.start.toEpochMilli()).withValue(Events.DTEND,target.end.toEpochMilli())
                .withValue(Events.EVENT_TIMEZONE,target.zone)
            fields = true
        }
        if (fields) operations.add(update.withExpectedCount(1).build())
        if (target.alarms != event.alarms) {
            val selection = "${Reminders.EVENT_ID} = ?"
            operations.add(ContentProviderOperation.newAssertQuery(Reminders.CONTENT_URI).withSelection(selection,arrayOf(id))
                .withExpectedCount(event.alarms.size).build())
            val old = (event.alarms - target.alarms.toSet()).singleOrNull()
            val added = (target.alarms - event.alarms.toSet()).singleOrNull()
            if (old != null) {
                val filter = "$selection AND ${Reminders.MINUTES} = ? AND ${Reminders.METHOD} = ?"
                val params = arrayOf(id, old.minutes.toString(), old.method.toString())
                val cursor = resolver.query(Reminders.CONTENT_URI, arrayOf(Reminders._ID), filter, params, null)
                    ?: throw ToolProblem("无法定位选定的提醒。")
                val reminderId = cursor.use {
                    if (!it.moveToFirst()) throw ToolProblem("选定提醒已变化。")
                    val found = it.getLong(0)
                    if (it.moveToNext()) throw ToolProblem("有重复的提醒记录。")
                    found
                }
                operations.add(ContentProviderOperation.newAssertQuery(Reminders.CONTENT_URI)
                    .withSelection("$filter AND ${Reminders._ID} = ?", arrayOf(*params, reminderId.toString())).withExpectedCount(1).build())
                // CalendarProvider's by-ID update explicitly reschedules alarms after a minutes change.
                val uri = ContentUris.withAppendedId(Reminders.CONTENT_URI, reminderId)
                val op = if (added == null) ContentProviderOperation.newDelete(uri)
                    else ContentProviderOperation.newUpdate(uri).withValue(Reminders.MINUTES,added.minutes)
                operations.add(op.withExpectedCount(1).build())
            } else if (added != null) operations.add(ContentProviderOperation.newInsert(Reminders.CONTENT_URI)
                .withValue(Reminders.EVENT_ID,event.id).withValue(Reminders.MINUTES,added.minutes).withValue(Reminders.METHOD,added.method).build())
        }
        resolver.applyBatch(CalendarContract.AUTHORITY,operations)
    }

    private fun search(query: CalendarSearch, zone: ZoneId): JsonObject {
        val instances = query.from != null
        val idColumn = if (instances) Instances.EVENT_ID else Events._ID
        val startColumn = if (instances) Instances.BEGIN else Events.DTSTART
        val endColumn = if (instances) Instances.END else Events.DTEND
        val columns = arrayOf(idColumn, Events.TITLE, Events.CALENDAR_ID, Calendars.CALENDAR_DISPLAY_NAME,
            startColumn, endColumn, Events.EVENT_TIMEZONE, Events.ALL_DAY, Events.CUSTOM_APP_PACKAGE,
            Events.CUSTOM_APP_URI, Calendars.CALENDAR_ACCESS_LEVEL) + editorFields + recurrenceFields
        val filters = mutableListOf("${Calendars.VISIBLE} = 1", "${Calendars.CALENDAR_ACCESS_LEVEL} >= ?", "${Events.DELETED} = 0")
        val params = mutableListOf(Calendars.CAL_ACCESS_READ.toString())
        query.title?.let {
            filters.add("${Events.TITLE} LIKE ? ESCAPE '\\'")
            params.add(calendarTitlePattern(it))
        }
        val uri = if (query.from != null && query.until != null) {
            // Android stores all-day boundaries at UTC midnight regardless of the device timezone.
            fun millis(date: LocalDate, z: ZoneId) = date.atStartOfDay(z).toInstant().toEpochMilli()
            val localStart = millis(query.from, zone)
            val localEnd = millis(query.until, zone)
            val utcStart = millis(query.from, ZoneOffset.UTC)
            val utcEnd = millis(query.until, ZoneOffset.UTC)
            fun overlap(allDay: Int, start: Long, end: Long): String {
                params.addAll(listOf(end.toString(), start.toString(), start.toString()))
                return "(${Events.ALL_DAY} = $allDay AND $startColumn < ? AND ($endColumn > ? OR $startColumn = ?))"
            }
            filters.add("(${overlap(0, localStart, localEnd)} OR ${overlap(1, utcStart, utcEnd)})")
            Instances.CONTENT_URI.buildUpon().appendPath(minOf(localStart, utcStart).toString())
                .appendPath(maxOf(localEnd, utcEnd).toString()).build()
        } else Events.CONTENT_URI
        val sort = if (instances) "$startColumn ASC, $idColumn ASC" else "$startColumn DESC, $idColumn ASC"
        val cursor = resolver.query(uri, columns, filters.joinToString(" AND "), params.toTypedArray(), sort)
            ?: throw ToolProblem("日历服务暂时无法查询事件。")
        val mayWrite = context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
        val events = mutableListOf<JsonObject>()
        val more = cursor.use {
            while (events.size < query.limit && it.moveToNext()) {
                val id = it.getLong(0)
                val allDay = it.getInt(7) != 0
                val recurring = it.recurs()
                val own = rows.recordedHere(id, it.getString(8), it.getString(9))
                val title = it.getString(1).orEmpty()
                val eventZone = runCatching { ZoneId.of(it.getString(6).orEmpty()) }.getOrDefault(zone)
                fun time(index: Int): JsonElement {
                    if (it.isNull(index)) return JsonNull
                    val instant = Instant.ofEpochMilli(it.getLong(index))
                    return JsonPrimitive(if (allDay) instant.atZone(ZoneOffset.UTC).toLocalDate().toString()
                        else instant.atZone(eventZone).toOffsetDateTime().toString())
                }
                events += buildJsonObject {
                    put("eventId", id)
                    put("title", title.take(512))
                    put("calendarId", it.getLong(2))
                    put("calendarName", it.getString(3).orEmpty().take(256))
                    put("start", time(4))
                    put("end", time(5))
                    put("allDay", allDay)
                    put("recurring", recurring)
                    put("prismCreated", own)
                    val editable = title.isNotBlank() && title.length <= 512 && it.getInt(10) >= Calendars.CAL_ACCESS_CONTRIBUTOR
                    put("canUpdate", mayWrite && own && !recurring && editable)
                    put("canOpenEditor", editable && it.editorAllowed())
                    put("canDelete", mayWrite && own && !recurring && title.isNotBlank() && title.length <= 512 &&
                        it.getInt(10) >= Calendars.CAL_ACCESS_CONTRIBUTOR)
                }
            }
            it.moveToNext()
        }
        return buildJsonObject {
            put("source", "Android CalendarProvider")
            put("resultType", if (instances) "occurrences" else "events")
            if (instances) {
                put("from", query.from.toString())
                put("to", query.until.toString())
                put("timeZone", zone.id)
            }
            put("events", JsonArray(events))
            put("hasMore", more)
        }
    }
}

internal data class SelectedCalendarEvent(val title: String, val marker: String, val calendarId: Long,
                                         val recordedHere: Boolean, val recurs: Boolean, val writable: Boolean,
                                         val allDay: Boolean = false, val editorAllowed: Boolean = true)

private fun validateEventSelection(id: Long, title: String) {
    if (id <= 0 || title.isBlank() || title.length > 512) throw ToolProblem("需要有效的事件 ID 和完整标题。")
}

internal fun selectCalendarEditor(expectedTitle: String, event: SelectedCalendarEvent?) {
    if (event == null || event.title != expectedTitle) throw ToolProblem("事件不存在或标题已变化，请重新查询。")
    if (!event.writable || !event.editorAllowed) throw ToolProblem("该事件只读或日历已隐藏。")
}

internal data class CalendarEditState(val selected: SelectedCalendarEvent, val stored: StoredReminder)

internal class CalendarUpdate(private val args: JsonObject) {
    val id = args.integer("eventId")
    val expectedTitle = args.string("expectedTitle")
    val changesTime = listOf("start","end","timeZone").any { it in args }
    private val changesAlarm = "minutesBefore" in args
    private val newTitle = if ("newTitle" in args) args.string("newTitle").trim() else null
    private fun minute(key: String, minimum: Long) = args.integer(key).takeIf { it in minimum..Int.MAX_VALUE.toLong() }
        ?.toInt() ?: throw ToolProblem("提醒分钟数超出范围。")
    private val newMinutes = if (changesAlarm && args["minutesBefore"] != JsonNull) minute("minutesBefore",0) else null
    private val selectedMinutes = if ("currentMinutesBefore" in args) minute("currentMinutesBefore",-1) else null

    init {
        args.only("eventId","expectedTitle","newTitle","start","end","timeZone","minutesBefore","currentMinutesBefore")
        validateEventSelection(id,expectedTitle)
        if (newTitle != null && (newTitle.length > 512 || newTitle.any(Char::isISOControl))) throw ToolProblem("新标题无效。")
        if (!changesAlarm && selectedMinutes != null) throw ToolProblem("指定原提醒时也需要 minutesBefore。")
        if (!changesTime && !changesAlarm && newTitle == null) throw ToolProblem("请至少指定一项修改。")
    }

    fun receipt(state: CalendarEditState): String {
        val event = state.stored
        val material = buildJsonArray {
            add(JsonObject(args.toSortedMap())); add(state.selected.marker); add(event.id); add(event.calendarId)
            add(event.title); add(event.start.toString()); add(event.end.toString()); add(event.zone)
            for (alarm in event.alarms.sortedWith(compareBy<StoredAlarm> { it.method }.thenBy { it.minutes }))
                addJsonArray { add(alarm.method); add(alarm.minutes) }
        }
        return MessageDigest.getInstance("SHA-256").digest(material.toString().toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun desired(event: StoredReminder, chooseMethod: (StoredReminder) -> Int): StoredReminder {
        var result = event.copy(title = newTitle ?: event.title)
        if (changesTime) {
            try {
                val zone = ZoneId.of(if ("timeZone" in args) args.string("timeZone") else event.zone)
                val start = if ("start" in args) args.string("start") else event.start.atZone(zone).toOffsetDateTime().toString()
                val end = if ("end" in args) args.string("end") else {
                    val time = OffsetDateTime.parse(start).toInstant().plus(Duration.between(event.start,event.end))
                    time.atZone(zone).toOffsetDateTime().toString()
                }
                val timing = ReminderRequest.parse(buildJsonObject {
                    put("title",result.title); put("start",start); put("end",end); put("timeZone",zone.id); put("minutesBefore",0)
                })
                result = result.copy(start = timing.start,end = timing.end,zone = timing.zone.id)
            } catch (_: DateTimeException) { throw ToolProblem("日期或时区无效，请提供含 UTC 偏移的时间。") }
        }
        if (changesAlarm) {
            val matching = event.alarms.filter { it.method in 0..1 && (selectedMinutes == null || it.minutes == selectedMinutes) }
            if (matching.size > 1) throw ToolProblem("有多条匹配通知，请提供 currentMinutesBefore 或使用系统编辑界面。")
            val old = matching.singleOrNull()
            if (selectedMinutes != null && old == null) throw ToolProblem("指定的原通知已不存在，请重新读取事件。")
            val new = newMinutes?.let { minutes -> StoredAlarm(minutes, old?.method ?: chooseMethod(event)) }
            if (old != new) {
                if (new != null && new in event.alarms) throw ToolProblem("同一通知已存在，请核对现有提醒。")
                result = result.copy(alarms = event.alarms.filter { it != old } + listOfNotNull(new))
            }
        }
        return result
    }
}

internal fun updateSelectedReminder(update: CalendarUpdate, read: () -> CalendarEditState, priorReceipt: () -> String?,
        saveReceipt: (String) -> Unit, chooseMethod: (StoredReminder) -> Int,
        apply: (CalendarEditState, StoredReminder) -> Unit): Pair<StoredReminder, String> {
    val before = read()
    val current = update.receipt(before)
    if (priorReceipt() == current) return before.stored to "already_applied"
    if (before.selected.title != update.expectedTitle) throw ToolProblem("事件标题与选定记录不符，请重新搜索。")
    val target = update.desired(before.stored,chooseMethod)
    val receipt = update.receipt(before.copy(stored = target))
    if (receipt == current) return before.stored to "already_applied"
    // Record intent before the atomic write so a lost reply after renaming can be verified on retry.
    saveReceipt(receipt)
    try { apply(before,target) } catch (e: Exception) {
        val after = read()
        if (update.receipt(after) == receipt) return after.stored to "updated"
        if (e is SecurityException) throw e
        throw ToolProblem("未能核验日历修改，事件或提醒可能已变化，请重新读取。")
    }
    val after = read()
    if (update.receipt(after) != receipt) throw ToolProblem("修改后的日程或提醒与请求不一致，请重新读取。")
    return after.stored to "updated"
}

internal fun deleteSelectedEvent(title: String, read: () -> SelectedCalendarEvent?,
                                 remove: (SelectedCalendarEvent) -> Int): String {
    val event = read() ?: return "already_absent"
    if (event.title != title) throw ToolProblem("事件标题已变更或与选定记录不符。请重新搜索。")
    if (!event.recordedHere) throw ToolProblem("只能删除此 Prism 安装创建并记录的事件。")
    if (event.recurs) throw ToolProblem("此事件属于重复日程。请在系统日历中选择需要删除的范围。")
    if (!event.writable) throw ToolProblem("该日历隐藏或当前不可写。")
    val count = remove(event)
    if (read() != null || count !in 0..1) throw ToolProblem("未能确认事件已删除，记录可能已变更。请重新查询。")
    return if (count == 1) "deleted" else "already_absent"
}
