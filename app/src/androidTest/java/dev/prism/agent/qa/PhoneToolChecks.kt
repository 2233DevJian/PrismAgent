package dev.prism.agent.qa

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.provider.CalendarContract
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.tools.PhoneToolsServer
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.serialization.json.*

/** Installed only for device QA. Every side effect belongs to a uniquely named test fixture. */
class PhoneToolChecks : Instrumentation() {
    private var scenario: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        scenario = arguments?.getString("scenario")
        start()
    }

    override fun onStart() {
        val result = runCatching {
            when (scenario) {
                null -> verifyTools()
                "notificationReply" -> verifyNotificationReply(this)
                "compute" -> verifyCompute(targetContext)
                "chatUi" -> verifyChatUi(this)
                "providers" -> verifyProviderInterfaces(targetContext)
                "skills" -> verifySkillCreator(targetContext)
                "agentContext" -> verifyAgentContext(targetContext)
                "contextTools" -> verifyContextTools(targetContext)
                else -> error("Unknown QA scenario")
            }
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("checks", result.getOrElse { "FAIL: ${it.message}" })
        })
    }

    private fun verifyTools(): String {
        val context = targetContext
        verifyScreenshotArtifacts(context)
        verifyPdfReceiptRecovery(context)
        val task = UUID.randomUUID().toString()
        val title = "Prism QA ${task.take(8)}"
        var event = 0L
        var deleted = 0L
        var uri: android.net.Uri? = null
        val server = PhoneToolsServer(context, { event = it }, { deleted = it }, { uri = it })
        try {
            server.start()
            server.beginTask(task)
            fun call(name: String, input: JsonObject): JsonObject {
                val connection = URL(server.url).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.connectTimeout = 5000
                    connection.readTimeout = 15000
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setRequestProperty("Accept", "application/json, text/event-stream")
                    connection.setRequestProperty("Authorization", "Bearer ${server.token}")
                    connection.doOutput = true
                    val body = buildJsonObject {
                        put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                        putJsonObject("params") { put("name", name); put("arguments", input) }
                    }.toString().toByteArray()
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                    check(connection.responseCode == 200)
                    val reply = Json.parseToJsonElement(connection.inputStream.bufferedReader().use { it.readText() })
                        .jsonObject.getValue("result").jsonObject
                    val text = reply.getValue("content").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content
                    check(!reply.getValue("isError").jsonPrimitive.boolean) { "$name: $text" }
                    return Json.parseToJsonElement(text).jsonObject
                } finally { connection.disconnect() }
            }
            val start = ZonedDateTime.now().plusDays(6).withNano(0)
            call("create_calendar_reminder", buildJsonObject {
                put("title", title); put("start", start.toOffsetDateTime().toString())
                put("end", start.plusMinutes(5).toOffsetDateTime().toString())
                put("timeZone", ZoneId.systemDefault().id); put("minutesBefore", 0)
            })
            check(event > 0)
            val query = buildJsonObject { put("title", title) }
            check(title in call("search_calendar_events", query).toString())
            val revised = call("update_calendar_reminder", buildJsonObject {
                put("eventId", event); put("expectedTitle", title); put("minutesBefore", 10)
            })
            check(revised["verified"]?.jsonPrimitive?.boolean == true)
            check(revised.getValue("reminders").jsonArray.any { it.jsonObject["minutesBefore"]?.jsonPrimitive?.int == 10 })
            val skillNames = call("list_skills", buildJsonObject {}).getValue("skills").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
            val installed = SkillBook(context).allSkills
            check(installed.filter { it.builtIn }.map { it.name }.toSet() == setOf(
                "prism-calendar", "prism-phone", "prism-files", "prism-word", "prism-pdf", "prism-sheets", "prism-slides",
                "prism-app-automation", "prism-messaging-social", "prism-comms", "prism-notifications",
                "prism-device-control", "prism-clock-schedule", "prism-travel-location", "prism-web-research",
                "prism-media-camera", "prism-data-workflow", "prism-skill-creator",
            ))
            check(skillNames.sorted() == installed.filter { it.enabled }.map { it.name }.sorted())
            for (name in listOf("get_device_info", "get_storage_status", "get_power_status", "get_network_status"))
                check(call(name, buildJsonObject {}).isNotEmpty())
            val receipt = call("delete_calendar_event", buildJsonObject { put("title", title); put("eventId", event) })
            check(receipt["verifiedAbsent"]?.jsonPrimitive?.boolean == true && event == deleted)
            check(title !in call("search_calendar_events", query).getValue("events").toString())
            val product = call("write_artifact", buildJsonObject {
                put("name", title); put("format", "txt"); put("content", "第一项：周五提交。\n第二项：附原始记录。")
            })
            check(product["verified"]?.jsonPrimitive?.boolean == true)
            val file = product.getValue("file").jsonObject
            val reread = call("read_task_file", buildJsonObject { put("fileId", file.getValue("fileId")) })
            check(reread["text"]?.jsonPrimitive?.content == "第一项：周五提交。\n第二项：附原始记录。")
            return "OK: 18 bundled skills and enabled catalog, device/storage/power/network, calendar create/search/update/delete/re-search, TXT write/readback over authenticated MCP"
        } finally {
            if (event > 0 && event != deleted)
                context.contentResolver.delete(CalendarContract.Events.CONTENT_URI,
                    "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.TITLE} = ? AND ${CalendarContract.Events.CUSTOM_APP_PACKAGE} = ?",
                    arrayOf(event.toString(), title, context.packageName))
            uri?.let { context.contentResolver.delete(it, null, null) }
            server.close()
        }
    }
}
