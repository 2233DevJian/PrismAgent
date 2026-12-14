package dev.prism.agent.tools

import android.app.AppOpsManager
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.serialization.json.*

internal fun deviceTimeInfo(args: JsonObject, instant: Instant = Instant.now()): JsonObject {
    args.only("timeZone")
    val zone = if ("timeZone" !in args) ZoneId.systemDefault() else try {
        ZoneId.of(args.string("timeZone"))
    } catch (_: DateTimeException) { throw ToolProblem("请填写有效时区，例如 Asia/Shanghai。") }
    val time = instant.atZone(zone)
    return buildJsonObject {
        put("deviceTime", time.toOffsetDateTime().toString())
        put("timeZone", zone.id)
        put("utcOffset", time.offset.id)
        put("timestampMs", instant.toEpochMilli())
        put("date", time.toLocalDate().toString())
        put("time", time.toLocalTime().withNano(0).format(DateTimeFormatter.ISO_LOCAL_TIME))
        put("year", time.year)
        put("month", time.monthValue)
        put("day", time.dayOfMonth)
        put("weekday", time.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault()))
        put("weekdayIndex", time.dayOfWeek.value)
    }
}

internal fun hasUsageAccess(context: Context): Boolean {
    val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
    return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, context.applicationInfo.uid, context.packageName) ==
        AppOpsManager.MODE_ALLOWED
}

private const val DAY_MS = 86_400_000L

internal data class UsageWindow(val begin: Long, val end: Long, val top: Int) {
    companion object {
        fun parse(args: JsonObject, zone: ZoneId, now: Instant): UsageWindow {
            args.only("range", "begin", "end", "top")
            fun parseTime(key: String): Long {
                val text = args.toolText(key, 64).trim()
                text.toLongOrNull()?.let { return it }
                try {
                    val time = DateTimeFormatter.ISO_DATE_TIME.parseBest(text, OffsetDateTime::from, LocalDateTime::from)
                    val instant = if (time is OffsetDateTime) time.toInstant() else LocalDateTime.from(time).atZone(zone).toInstant()
                    return instant.toEpochMilli()
                } catch (_: DateTimeException) {
                    return try { LocalDate.parse(text).atStartOfDay(zone).toInstant().toEpochMilli() }
                    catch (_: DateTimeException) { throw ToolProblem("$key 需要 ISO 日期、日期时间或毫秒时间戳。") }
                }
            }
            val end = if ("end" in args) minOf(parseTime("end"), now.toEpochMilli()) else now.toEpochMilli()
            val reference = Instant.ofEpochMilli(end).atZone(zone)
            val begin = if ("begin" in args) parseTime("begin") else {
                when (if ("range" in args) args.string("range") else "today") {
                    "today" -> reference.toLocalDate().atStartOfDay(zone)
                    "week" -> reference.minusDays(7)
                    else -> throw ToolProblem("range 需要 today 或 week。")
                }.toInstant().toEpochMilli()
            }
            if (begin < 0 || begin >= end || end - begin > 31 * DAY_MS)
                throw ToolProblem("请选择开始早于结束且不超过 31 天的时间段。")
            return UsageWindow(begin, end, if ("top" in args) args.toolInt("top", 1..50) else 10)
        }
    }
}

/** Attribute each visible interval to the most recently resumed activity, including in split screen. */
internal class ScreenUsage(private val window: UsageWindow, private val homePackages: Set<String>) {
    private val totals = mutableMapOf<String, Long>()
    private var previous = window.begin
    private var app: String? = null
    private var activity: String? = null
    private var interactive = true
    private var locked = false

    private fun advance(until: Long) {
        val time = until.coerceIn(previous, window.end)
        val elapsed = time - previous
        previous = time
        val active = app ?: return
        if (elapsed > 0 && interactive && !locked && active !in homePackages)
            totals[active] = (totals[active] ?: 0L) + elapsed
    }

    fun observe(event: Int, time: Long, pkg: String?, component: String?) {
        if (event == Event.DEVICE_STARTUP) app = null // A reboot may have no matching shutdown.
        advance(time)
        when (event) {
            Event.ACTIVITY_RESUMED -> { app = pkg; activity = component }
            Event.ACTIVITY_PAUSED, Event.ACTIVITY_STOPPED ->
                if (app == pkg && (activity == component || component == null)) app = null
            Event.SCREEN_INTERACTIVE -> interactive = true
            Event.SCREEN_NON_INTERACTIVE -> interactive = false
            Event.KEYGUARD_SHOWN -> locked = true
            Event.KEYGUARD_HIDDEN -> locked = false
            Event.DEVICE_SHUTDOWN -> { app = null; interactive = false }
            Event.DEVICE_STARTUP -> { interactive = true; locked = false }
        }
    }

    fun finish(): Map<String, Long> {
        advance(window.end)
        return totals
    }
}

internal class DeviceUtilities(private val app: Context, private val checkActive: () -> Unit) {
    fun call(name: String, args: JsonObject): JsonObject = when (name) {
        "get_screen_time" -> screenTime(args)
        "text_to_speech" -> {
            args.only("text", "language")
            val language = if ("language" in args) args.toolText("language", 48) else null
            DeviceSpeech.speak(app, args.toolText("text", 16_000), language, checkActive)
        }
        "get_speech_status" -> { args.only(); DeviceSpeech.status() }
        "stop_speech" -> { args.only(); DeviceSpeech.stop(checkActive) }
        else -> throw ToolProblem("未知设备工具。")
    }

    private fun screenTime(args: JsonObject): JsonObject {
        val zone = ZoneId.systemDefault()
        val window = UsageWindow.parse(args, zone, Instant.now())
        if (!hasUsageAccess(app)) throw HumanActionRequired("请打开 Prism 的「全部设置 → 权限管理 → 应用使用情况」，允许访问使用记录，再继续。")
        val manager = app.getSystemService(UsageStatsManager::class.java)
        val packages = app.packageManager
        val homes = packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .map { it.activityInfo.packageName }.toSet()
        val usage = ScreenUsage(window, homes)
        val event = Event()
        // Seed intervals already in progress and bound the size of each Android event batch.
        var cursor = (window.begin - DAY_MS).coerceAtLeast(0)
        while (cursor < window.end) {
            checkActive()
            val next = minOf(window.end, cursor + DAY_MS)
            val events = manager.queryEvents(cursor, next) ?: throw ToolProblem("系统未返回使用记录，请检查授权和解锁状态。")
            while (events.getNextEvent(event)) {
                usage.observe(event.eventType, event.timeStamp, event.packageName, event.className)
            }
            cursor = next
        }
        if (!hasUsageAccess(app)) throw ToolProblem("读取应用使用记录的授权已撤销。")
        val totals = usage.finish()
        return buildJsonObject {
            put("begin", Instant.ofEpochMilli(window.begin).atZone(zone).toOffsetDateTime().toString())
            put("end", Instant.ofEpochMilli(window.end).atZone(zone).toOffsetDateTime().toString())
            put("timeZone", zone.id)
            put("totalForegroundMs", totals.values.sum())
            put("appCount", totals.size)
            put("note", "按系统留存事件估算，排除桌面和锁屏。较早的记录可能不完整。")
            putJsonArray("apps") {
                for ((pkg, duration) in totals.entries.sortedByDescending { it.value }.take(window.top)) {
                    val label = try { packages.getApplicationLabel(packages.getApplicationInfo(pkg, 0)).toString() }
                    catch (_: PackageManager.NameNotFoundException) { pkg }
                    addJsonObject { put("name", label); put("packageName", pkg); put("foregroundMs", duration) }
                }
            }
        }
    }

    companion object {
        val definitions = listOf(
            tool("get_screen_time", "按 Android 留存事件估算应用前台时长，返回总计和各应用排名。需要按需授予应用使用情况访问权限。", mapOf(
                "range" to schemaField("string", "today 为当天，week 为最近七天。默认 today。"),
                "begin" to schemaField("string", "提供时覆盖 range。支持 ISO 日期、日期时间或毫秒时间戳。无偏移使用手机时区。"),
                "end" to schemaField("string", "截止时间（不含），格式同 begin。默认现在。"),
                "top" to schemaField("integer", "返回前几项，1–50，默认 10。")
            ), setOf("range", "begin", "end", "top")),
            tool("text_to_speech", "用户要求朗读时，用系统语音引擎播放文字。返回入队状态，结束任务后可继续播放。", mapOf(
                "text" to schemaField("string", "朗读正文，最多 16000 字符。"),
                "language" to schemaField("string", "可选语言标签，例如 zh-CN、en-US。默认使用系统语音语言。")
            ), setOf("language")),
            tool("get_speech_status", "查看最近一次 Prism 朗读是否入队、播放中、已结束或失败。"),
            tool("stop_speech", "停止 Prism 的朗读，并取消尚未播放的段落。")
        )
    }
}
