package dev.prism.agent.tools

import java.security.MessageDigest
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.json.*

internal class ToolProblem(message: String) : Exception(message)

internal fun JsonObject.string(name: String): String {
    val value = this[name] as? JsonPrimitive
    return value?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        ?: throw ToolProblem("参数 $name 需要非空字符串。")
}

internal fun JsonObject.integer(name: String): Long {
    val value = this[name] as? JsonPrimitive
    return value?.takeUnless { it.isString }?.longOrNull ?: throw ToolProblem("参数 $name 需要整数。")
}

internal fun JsonObject.only(vararg names: String) {
    if (keys.any { it !in names }) throw ToolProblem("参数中有工具未声明的字段。")
}

internal data class ReminderRequest(val key: String, val title: String, val start: Instant, val end: Instant,
                                   val zone: ZoneId, val minutes: Int) {
    companion object {
        fun parse(input: JsonObject): ReminderRequest {
            input.only("operationKey", "title", "start", "end", "timeZone", "minutesBefore")
            val key = if ("operationKey" in input) input.string("operationKey") else "primary"
            val title = input.string("title").trim()
            if (key.length > 100 || title.length > 512 || (key + title).any(Char::isISOControl))
                throw ToolProblem("标题或操作标识过长，或含控制字符。")
            val minutes = input.integer("minutesBefore")
            if (minutes !in 0..Int.MAX_VALUE.toLong()) throw ToolProblem("提前分钟数超出范围。")
            try {
                val zoneName = input.string("timeZone")
                if (zoneName !in ZoneId.getAvailableZoneIds()) throw ToolProblem("请提供 IANA 时区，例如 Asia/Singapore 或 UTC。")
                val zone = ZoneId.of(zoneName)
                fun parseTime(name: String): Instant {
                    val value = OffsetDateTime.parse(input.string(name))
                    if (!zone.rules.isValidOffset(value.toLocalDateTime(), value.offset))
                        throw ToolProblem("$name 的本地时间和 UTC 偏移与时区 ${zone.id} 不一致。")
                    if (value.year !in 1..9999 || value.nano % 1_000_000 != 0)
                        throw ToolProblem("$name 需要四位年份，精度最多为毫秒。")
                    return value.toInstant()
                }
                val start = parseTime("start")
                val end = parseTime("end")
                if (end <= start) throw ToolProblem("结束时间必须晚于开始时间。")
                return ReminderRequest(key, title, start, end, zone, minutes.toInt())
            } catch (e: DateTimeException) {
                throw ToolProblem("日期或时区无效。请提供带 UTC 偏移的 ISO 日期时间和有效时区。")
            }
        }
    }
}

internal data class StoredAlarm(val minutes: Int, val method: Int)
internal data class StoredReminder(val id: Long, val calendarId: Long, val calendarName: String, val title: String,
                                  val start: Instant, val end: Instant, val zone: String, val alarms: List<StoredAlarm>) {
    fun asJson() = buildJsonObject {
        put("eventId", id)
        put("calendarId", calendarId)
        put("calendarName", calendarName)
        put("title", title)
        val tz = runCatching { ZoneId.of(zone) }.getOrNull() ?: java.time.ZoneOffset.UTC
        put("start", start.atZone(tz).toOffsetDateTime().toString())
        put("end", end.atZone(tz).toOffsetDateTime().toString())
        put("timeZone", zone)
        putJsonArray("reminders") {
            alarms.forEach { alarm -> addJsonObject { put("minutesBefore", alarm.minutes); put("method", alarm.method) } }
        }
        put("eventUri", "content://com.android.calendar/events/$id")
    }
}

internal interface ReminderRows {
    fun authorize(write: Boolean)
    fun knownId(marker: String): Long?
    fun remember(marker: String, id: Long)
    fun insert(marker: String, request: ReminderRequest): Long
    fun read(id: Long, marker: String? = null): StoredReminder
}

internal class ReminderWriter(private val rows: ReminderRows) {
    @Synchronized fun create(taskId: String, request: ReminderRequest, now: Instant): StoredReminder {
        rows.authorize(write = true)
        val identity = MessageDigest.getInstance("SHA-256").digest(("${taskId.length}:$taskId${request.key}").toByteArray())
        val marker = "prism://reminders/" + identity.joinToString("") { "%02x".format(it) }
        val id = rows.knownId(marker) ?: run {
            if (request.start.minusSeconds(request.minutes * 60L) <= now)
                throw ToolProblem("提醒时间已过，请先读取设备时间并核对开始时间和提前量。")
            try {
                rows.insert(marker, request)
            } catch (failure: Exception) {
                // A reply can be lost after the provider committed the entire batch.
                rows.knownId(marker) ?: throw failure
            }
        }
        rows.remember(marker, id)
        val event = rows.read(id, marker)
        if (event.title != request.title || event.start != request.start || event.end != request.end ||
            event.zone != request.zone.id || event.alarms.none { it.minutes == request.minutes && it.method in 0..1 })
            throw ToolProblem("日历记录 $id 已存在，回读的内容与请求不一致。请打开记录核对。")
        return event
    }
}

// CalendarContract.Reminders.METHOD_ALERT = 1, METHOD_DEFAULT = 0.
internal fun notificationMethod(maxReminders: Int?, allowed: String?): Int? {
    if (maxReminders != null && maxReminders < 1) return null
    val methods = allowed?.split(',')?.map { it.trim() }
    return when {
        methods == null || "1" in methods -> 1
        "0" in methods -> 0
        else -> null
    }
}
