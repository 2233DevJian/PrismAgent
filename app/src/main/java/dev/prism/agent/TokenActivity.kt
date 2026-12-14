package dev.prism.agent

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.*

internal data class DayTokens(val total: Long, val input: Long, val output: Long) {
    fun json() = buildJsonObject { put("total", total); put("input", input); put("output", output) }
}

private fun JsonObject.count(key: String) =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }

private fun cumulative(usage: JsonObject?): DayTokens {
    val counts = usage?.get("total") as? JsonObject
    val input = counts?.count("inputTokens") ?: 0
    val output = counts?.count("outputTokens") ?: 0
    return DayTokens(counts?.count("totalTokens") ?: (input + output), input, output)
}

internal fun readTokenDays(raw: String): Map<String, DayTokens> {
    if (raw.isEmpty()) return emptyMap()
    val obj = try { Json.parseToJsonElement(raw) as? JsonObject } catch (_: IllegalArgumentException) { null }
    return buildMap {
        obj?.forEach { (day, value) ->
            if (day.length != 10 || runCatching { LocalDate.parse(day) }.isFailure) return@forEach
            val counts = value as? JsonObject ?: return@forEach
            put(day, DayTokens(counts.count("total") ?: return@forEach, counts.count("input") ?: 0, counts.count("output") ?: 0))
        }
    }
}

internal fun Map<String, DayTokens>.daysJson() = JsonObject(mapValues { it.value.json() })
private fun dayAt(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()

internal fun TaskRecord.activityDays(): Map<String, DayTokens> {
    if (tokenDays.isNotEmpty()) return tokenDays
    // Before daily accounting, only a cumulative task total and the task dates were stored.
    val previous = cumulative(usage.usageCounters())
    val time = startedAt.takeIf { it > 0 } ?: progressAt
    return if (time > 0 && previous.total > 0) mapOf(dayAt(time) to previous) else emptyMap()
}

internal fun TaskRecord.withUsage(report: JsonObject, now: Long = System.currentTimeMillis()): TaskRecord {
    val prior = usage.usageCounters()
    // A partial notification may contain only a limit or only the latest request.
    val merged = JsonObject(prior.orEmpty() + report.filterValues { it !is JsonNull })
    val before = cumulative(prior)
    val after = cumulative(merged)
    val days = activityDays()
    if (report["total"] !is JsonObject) return copy(usage = merged.toString(), tokenDays = days)
    val day = dayAt(now)
    val old = days[day] ?: DayTokens(0, 0, 0)
    fun increment(a: Long, b: Long) = (a - b).coerceAtLeast(0)
    val next = DayTokens(old.total + increment(after.total, before.total), old.input + increment(after.input, before.input),
        old.output + increment(after.output, before.output))
    return copy(usage = merged.toString(), tokenDays = days + (day to next))
}
