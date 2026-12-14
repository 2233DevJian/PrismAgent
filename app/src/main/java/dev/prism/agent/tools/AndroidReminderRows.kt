package dev.prism.agent.tools

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import java.time.Instant

internal class AndroidReminderRows(private val context: Context) : ReminderRows {
    private val resolver = context.contentResolver
    private val journal = context.getSharedPreferences("prism_reminder_ids", Context.MODE_PRIVATE)
    private val markerSelection = "${Events.CUSTOM_APP_PACKAGE} = ? AND ${Events.CUSTOM_APP_URI} = ? AND ${Events.DELETED} = 0"

    fun recordedHere(id: Long, appPackage: String?, marker: String?): Boolean =
        appPackage == context.packageName && marker != null && marker.startsWith("prism://reminders/") &&
            journal.getLong(marker, -1L) == id

    override fun authorize(write: Boolean) {
        fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        if (!granted(Manifest.permission.READ_CALENDAR) || (write && !granted(Manifest.permission.WRITE_CALENDAR)))
            throw ToolProblem("请在 Prism 中授予日历${if (write) "读写" else "读取"}权限，再重试。")
    }

    override fun knownId(marker: String): Long? {
        // Once observed, a deleted or edited event must be reported instead of being recreated.
        if (journal.contains(marker)) return journal.getLong(marker, -1)
        val cursor = resolver.query(Events.CONTENT_URI, arrayOf(Events._ID), markerSelection,
            arrayOf(context.packageName, marker), null) ?: throw ToolProblem("日历服务暂时无法查询已有事件。")
        return cursor.use {
            if (!it.moveToFirst()) return null
            val id = it.getLong(0)
            if (it.moveToNext()) throw ToolProblem("日历中有重复的操作标识，请检查现有记录。")
            id
        }
    }

    override fun remember(marker: String, id: Long) {
        if (!journal.edit().putLong(marker, id).commit()) throw ToolProblem("事件 $id 已写入，保存本机索引失败。请重试核验。")
    }

    private fun chooseCalendar(): Pair<Long, Int> {
        val columns = arrayOf(Calendars._ID, Calendars.MAX_REMINDERS, Calendars.ALLOWED_REMINDERS, Calendars.IS_PRIMARY)
        val filter = "${Calendars.VISIBLE} = 1 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
        val cursor = resolver.query(Calendars.CONTENT_URI, columns, filter,
            arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()), "${Calendars._ID} ASC")
            ?: throw ToolProblem("无法读取日历列表。")
        cursor.use {
            var secondary: Pair<Long, Int>? = null
            while (it.moveToNext()) {
                val maximum = if (it.isNull(1)) null else it.getInt(1)
                val method = notificationMethod(maximum, it.getString(2)) ?: continue
                val choice = it.getLong(0) to method
                if (it.getInt(3) == 1) return choice
                if (secondary == null) secondary = choice
            }
            return secondary ?: throw ToolProblem("没有可写且支持通知提醒的可见日历。请先在系统日历中添加或启用日历。")
        }
    }

    override fun insert(marker: String, request: ReminderRequest): Long {
        val (calendarId, method) = chooseCalendar()
        val operations = arrayListOf(
            ContentProviderOperation.newAssertQuery(Events.CONTENT_URI)
                .withSelection(markerSelection, arrayOf(context.packageName, marker))
                .withExpectedCount(0).build(),
            ContentProviderOperation.newInsert(Events.CONTENT_URI)
                .withValue(Events.CALENDAR_ID, calendarId)
                .withValue(Events.TITLE, request.title)
                .withValue(Events.DTSTART, request.start.toEpochMilli())
                .withValue(Events.DTEND, request.end.toEpochMilli())
                .withValue(Events.EVENT_TIMEZONE, request.zone.id)
                .withValue(Events.HAS_ALARM, 1)
                .withValue(Events.CUSTOM_APP_PACKAGE, context.packageName)
                .withValue(Events.CUSTOM_APP_URI, marker).build(),
            ContentProviderOperation.newInsert(Reminders.CONTENT_URI)
                .withValueBackReference(Reminders.EVENT_ID, 1)
                .withValue(Reminders.MINUTES, request.minutes)
                .withValue(Reminders.METHOD, method).build()
        )
        val eventUri = resolver.applyBatch(CalendarContract.AUTHORITY, operations)[1].uri
            ?: throw ToolProblem("日历没有返回新事件的 URI。")
        return ContentUris.parseId(eventUri)
    }

    override fun read(id: Long, marker: String?): StoredReminder {
        authorize(write = false)
        val columns = arrayOf(Events._ID, Events.CALENDAR_ID, Calendars.CALENDAR_DISPLAY_NAME, Events.TITLE,
            Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE)
        val filter = if (marker == null) "${Events.CUSTOM_APP_PACKAGE} = ? AND ${Events.DELETED} = 0" else markerSelection
        val args = if (marker == null) arrayOf(context.packageName) else arrayOf(context.packageName, marker)
        val cursor = resolver.query(Events.CONTENT_URI, columns, "${Events._ID} = ? AND $filter",
            arrayOf(id.toString(), *args), null) ?: throw ToolProblem("无法查询日历事件 $id。")
        val event = cursor.use {
            if (!it.moveToFirst()) throw ToolProblem("找不到由 Prism 写入的日历事件 $id，记录可能已被删除。")
            if (it.isNull(4) || it.isNull(5)) throw ToolProblem("日历事件 $id 缺少开始或结束时间。")
            StoredReminder(it.getLong(0), it.getLong(1), it.getString(2).orEmpty(), it.getString(3).orEmpty(),
                Instant.ofEpochMilli(it.getLong(4)), Instant.ofEpochMilli(it.getLong(5)), it.getString(6).orEmpty(), emptyList())
        }
        val alarmCursor = resolver.query(Reminders.CONTENT_URI, arrayOf(Reminders.MINUTES, Reminders.METHOD),
            "${Reminders.EVENT_ID} = ?", arrayOf(id.toString()), null) ?: throw ToolProblem("无法查询事件 $id 的提醒。")
        val alarms = alarmCursor.use {
            buildList { while (it.moveToNext()) add(StoredAlarm(it.getInt(0), it.getInt(1))) }
        }
        return event.copy(alarms = alarms)
    }
}
