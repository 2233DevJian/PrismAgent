package dev.prism.agent.qa

import android.content.Context
import android.content.ContextWrapper
import dev.prism.agent.*
import dev.prism.agent.session.*
import dev.prism.agent.tools.PhoneToolsServer
import dev.prism.agent.tools.phoneTools
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Exercise catalog, selection and the actual phone tool dispatcher without using a personal account. */
internal fun verifyProviderInterfaces(app: Context): String {
    val scope = "qa_" + UUID.randomUUID()
    val isolated = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(scope + name, mode)
    }
    val settings = ProviderSettings(isolated)
    val priorState = PrismState.changes.value
    try {
        for (protocol in listOf("openai", "anthropic")) {
            ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { http ->
                val served = CompletableFuture<Unit>()
                thread(isDaemon = true) {
                    try {
                        repeat(3) { round ->
                            http.accept().use { socket ->
                                socket.soTimeout = 15000
                                val input = DataInputStream(socket.getInputStream().buffered())
                                @Suppress("DEPRECATION")
                                fun line() = checkNotNull(input.readLine())
                                val start = line()
                                val headers = generateSequence(::line).takeWhile(String::isNotEmpty).associate {
                                    it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                                }
                                val size = headers["content-length"]?.toInt() ?: 0
                                require(size in 0..1_000_000)
                                val bytes = ByteArray(size).also(input::readFully)
                                val answer = when (round) {
                                    0 -> {
                                        check(start.startsWith("GET /v1/models "))
                                        """{"data":[{"id":"qa-model"}],"has_more":false}"""
                                    }
                                    else -> {
                                        val path = if (protocol == "anthropic") "messages" else "chat/completions"
                                        check(start.startsWith("POST /v1/$path "))
                                        val body = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                                        check(body["model"] == JsonPrimitive("qa-model"))
                                        check(body["temperature"] == JsonPrimitive(0.5))
                                        check(body["max_tokens"] == JsonPrimitive(1024))
                                        check(body.getValue("tools").jsonArray.size == phoneTools.size)
                                        if (round == 2) check("prism-word" in body.getValue("messages").toString())
                                        if (protocol == "anthropic" && round == 1)
                                            """{"stop_reason":"tool_use","content":[{"type":"tool_use","id":"t","name":"list_skills","input":{}}]}"""
                                        else if (round == 1)
                                            """{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"t","type":"function","function":{"name":"list_skills","arguments":"{}"}}]}}]}"""
                                        else if (protocol == "anthropic")
                                            """{"stop_reason":"end_turn","content":[{"type":"text","text":"verified"}]}"""
                                        else """{"choices":[{"finish_reason":"stop","message":{"content":"verified"}}]}"""
                                    }
                                }
                                val payload = answer.toByteArray()
                                val output = socket.getOutputStream()
                                output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                output.write(payload)
                                output.flush()
                            }
                        }
                        served.complete(Unit)
                    } catch (e: Throwable) { served.completeExceptionally(e) }
                }
                val url = "http://127.0.0.1:${http.localPort}/v1"
                settings.saveAccount("custom", url, protocol, "", "", localWithoutKey = true)
                val publicConfig = settings.publicState().getValue("providers").jsonObject.getValue("custom").jsonObject
                check(publicConfig["address"] == JsonPrimitive(url) && publicConfig["protocol"] == JsonPrimitive(protocol))
                check(publicConfig["configured"] == JsonPrimitive(true) && publicConfig["localWithoutKey"] == JsonPrimitive(true))
                check(publicConfig["hasKey"] == JsonPrimitive(false))
                runBlocking {
                    val connection = requireNotNull(settings.connection("custom"))
                    val revision = settings.revision("custom")
                    settings.saveDiscovery("custom", revision, ProviderApi(connection).models())
                    check(settings.customOptions("qa-model", connection) == CustomModelOptions())
                    val options = CustomModelOptions("别名", temperature = 0.5, maxOutputTokens = 1024)
                    settings.saveCustomOptions("qa-model", revision, options)
                    check(runCatching { settings.saveCustomOptions("qa-model", revision - 1, CustomModelOptions()) }.isFailure)
                    val restored = ProviderSettings(isolated).customOptions("qa-model", connection)
                    check(restored == options && settings.customOptions("other", connection) == CustomModelOptions())
                    val api = ProviderApi(connection, restored)
                    settings.setSlot(1, "custom", "qa-model")
                    settings.select("custom", "qa-model")
                    val selected = ProviderSettings(isolated).selected()
                    check(selected == ProviderModel("custom", "qa-model"))
                    PhoneToolsServer(app).use { server ->
                        server.start()
                        server.beginTask(scope)
                        var reply = ""
                        api.run(selected.model, "QA", "List skills", JsonArray(phoneTools), server.localCaller(), { reply += it }, {})
                        check(reply == "verified")
                    }
                }
                served.get(5, TimeUnit.SECONDS)
            }
        }
        PrismState.update { ScreenState() }
        val task = TaskRecord(scope, "QA", phase = TaskPhase.COMPLETED)
        PrismState.saveTask(isolated, task)
        PrismState.archive(isolated, task.id, true)
        PrismState.archive(isolated, task.id, false)
        check(PrismState.deleteArchived(isolated, task.id) != null)
        PrismState.archive(isolated, task.id, true)
        check(PrismState.deleteArchived(isolated, task.id) == null)
        check(PrismState.history(isolated).isEmpty() && PrismState.changes.value.task == null)
        return "OK: both REST protocols, model discovery, saved provider and slot, actual list_skills results in second request, archive restore and deletion"
    } finally {
        PrismState.update { priorState }
        for (name in listOf("prism_task", "provider_accounts")) app.deleteSharedPreferences(scope + name)
    }
}
