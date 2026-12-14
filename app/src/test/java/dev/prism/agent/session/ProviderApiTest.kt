package dev.prism.agent.session

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProviderApiTest {
    private val tools = Json.parseToJsonElement("""[{"name":"look","description":"Read screen","inputSchema":{"type":"object","properties":{}}}]""").jsonArray
    private val toolResult = obj("""{"content":[{"type":"text","text":"screen-7"},{"type":"image","mimeType":"image/png","data":"AQID"}],"isError":false}""")
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private class Endpoint(handle: (HttpExchange) -> Unit) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/", handle)
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}/test/v1"
        fun api(protocol: String, options: CustomModelOptions = CustomModelOptions()) =
            ProviderApi(ApiConnection(url, protocol, "local-secret"), options)
        override fun close() = server.stop(0)
    }

    private fun HttpExchange.reply(json: String, code: Int = 200) {
        val bytes = json.toByteArray()
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    @Test fun modelListUsesMatchingCredentialsAndAnthropicCursor() = runBlocking {
        for (protocol in listOf("anthropic", "openai")) {
            val requests = mutableListOf<List<String?>>()
            Endpoint { http ->
                requests += listOf(http.requestURI.toString(), http.requestHeaders.getFirst("Authorization"),
                    http.requestHeaders.getFirst("x-api-key"), http.requestHeaders.getFirst("anthropic-version"))
                http.reply(if (protocol == "anthropic" && http.requestURI.query == null)
                    """{"data":[{"id":"first"}],"last_id":"abc/1","has_more":true}"""
                else """{"data":[{"id":"other"}],"has_more":false}""")
            }.use { endpoint ->
                val ids = endpoint.api(protocol).models()
                if (protocol == "anthropic") {
                    assertEquals(listOf("first", "other"), ids)
                    assertEquals(listOf("/test/v1/models", null, "local-secret", "2023-06-01"), requests[0])
                    assertEquals("/test/v1/models?after_id=abc%2F1", requests[1][0])
                } else {
                    assertEquals(listOf("other"), ids)
                    assertEquals(listOf("/test/v1/models", "Bearer local-secret", null, null), requests.single())
                }
            }
        }
    }

    @Test fun connectionProbeUsesOneAuthenticatedModelsRequestAndChecksTheResponse() = runBlocking {
        val paths = mutableListOf<String>()
        Endpoint { http ->
            paths += http.requestMethod + " " + http.requestURI
            if (http.requestHeaders.getFirst("x-api-key") == "local-secret")
                http.reply("""{"data":[],"has_more":true,"last_id":"other"}""")
            else http.reply("""{"error":"not a model list"}""")
        }.use { endpoint ->
            endpoint.api("anthropic").probeModels()
            assertEquals(listOf("GET /test/v1/models"), paths)
            assertTrue(runCatching { endpoint.api("openai").probeModels() }.isFailure)
        }
    }

    @Test fun customParametersReachEachRequestWithoutChangingModelIdOrLosingToolResults() = runBlocking {
        val options = CustomModelOptions(displayName = "聊天模型", topP = 0.83, temperature = 0.0,
            contextLimit = 1, maxOutputTokens = 2017, effort = "ultra")
        for (protocol in listOf("openai", "anthropic")) {
            val bodies = mutableListOf<JsonObject>()
            Endpoint { http ->
                bodies += obj(http.requestBody.reader().readText())
                http.reply(when {
                    protocol == "anthropic" && bodies.size == 1 ->
                        """{"stop_reason":"tool_use","content":[{"type":"tool_use","id":"t1","name":"look","input":{}}]}"""
                    protocol == "anthropic" ->
                        """{"stop_reason":"end_turn","content":[{"type":"text","text":"done"}]}"""
                    bodies.size == 1 ->
                        """{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"t1","type":"function","function":{"name":"look","arguments":"{}"}}]}}]}"""
                    else -> """{"choices":[{"finish_reason":"stop","message":{"content":"done"}}]}"""
                })
            }.use { endpoint ->
                endpoint.api(protocol, options).run("org/model-id", "rules", "inspect", tools, { _, _ -> toolResult }, {}, {})
            }
            assertEquals(2, bodies.size)
            for (body in bodies) {
                assertEquals(JsonPrimitive("org/model-id"), body["model"])
                assertEquals(JsonPrimitive(0.83), body["top_p"])
                assertEquals(JsonPrimitive(0.0), body["temperature"])
                assertEquals(JsonPrimitive(2017), body["max_tokens"])
                assertNull(body["max_completion_tokens"])
                assertFalse(body.toString().contains(options.displayName))
                if (protocol == "openai") {
                    assertEquals(JsonPrimitive("xhigh"), body["reasoning_effort"])
                    val system = body.getValue("messages").jsonArray.first().jsonObject
                    assertEquals(JsonPrimitive("system"), system["role"])
                    assertEquals(JsonPrimitive("rules" + ULTRA_INSTRUCTIONS), system["content"])
                } else {
                    assertNull(body["reasoning_effort"])
                    assertEquals(JsonPrimitive("rules"), body["system"])
                }
            }
            assertTrue(bodies.last().getValue("messages").toString().contains("screen-7"))
        }
    }

    @Test fun customGptEffortMatchesTheWireValueAndRejectionNeverRetries() = runBlocking {
        val bodies = mutableListOf<JsonObject>()
        Endpoint { http ->
            bodies += obj(http.requestBody.reader().readText())
            if (bodies.last()["reasoning_effort"] == JsonPrimitive("max")) http.reply("private error", 400)
            else http.reply("""{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}""")
        }.use { endpoint ->
            for (value in listOf(null, "high", "default", "max")) {
                val model = "gpt-6.2-sol"
                val api = endpoint.api("openai", CustomModelOptions(effort = value))
                val requested = api.effortFor(model)
                val result = runCatching { api.run(model,"rules","task",tools,{ _, _ -> toolResult },{}, {}) }
                if (value == "max") {
                    val reason = requireNotNull(result.exceptionOrNull()).message.orEmpty()
                    assertTrue(reason.contains("推理"))
                    assertFalse(reason.contains("private error"))
                } else result.getOrThrow()
                assertEquals(value ?: "medium", requested)
                assertEquals(if (requested == "default") null else JsonPrimitive(requested), bodies.last()["reasoning_effort"])
            }
        }
        assertEquals(4, bodies.size)
    }

    @Test fun openAiEndpointUsesTheCompletionTokenLimit() = runBlocking {
        val bodies = mutableListOf<JsonObject>()
        Endpoint { http ->
            bodies += obj(http.requestBody.reader().readText())
            http.reply("""{"choices":[{"finish_reason":"stop","message":{"content":"done"}}]}""")
        }.use { endpoint ->
            val api = ProviderApi(ApiConnection("https://api.openai.com/v1", "openai", ""),
                CustomModelOptions(maxOutputTokens = 512)) {
                URL(endpoint.url).openConnection() as HttpURLConnection
            }
            api.run("o3", "rules", "inspect", tools, { _, _ -> toolResult }, {}, {})
        }
        assertEquals(JsonPrimitive(512), bodies.single()["max_completion_tokens"])
        assertNull(bodies.single()["max_tokens"])
    }

    @Test fun limitsDiscoveredModelsAndStopsAfterThirtyDistinctCursors() = runBlocking {
        var pages = 0
        Endpoint { http ->
            pages++
            http.reply("""{"data":[null,{"id":"model-$pages"}],"last_id":"page-$pages","has_more":true}""")
        }.use { endpoint ->
            assertEquals(30, endpoint.api("anthropic").models().size)
            assertEquals(30, pages)
        }
        Endpoint { http ->
            val models = (1..2010).joinToString(",") { """{"id":"model-$it"}""" }
            http.reply("""{"data":[$models],"last_id":"extra","has_more":true}""")
        }.use { endpoint -> assertEquals(2000, endpoint.api("anthropic").models().size) }
    }

    @Test fun openAiRetainsReasoningAndDeliversScreenAfterAllToolMessages() = runBlocking {
        val bodies = mutableListOf<JsonObject>()
        val paths = mutableListOf<String>()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val visible = StringBuilder()
        val usage = mutableListOf<JsonObject>()
        Endpoint { http ->
            paths += http.requestURI.path
            bodies += obj(http.requestBody.reader().readText())
            http.reply(if (bodies.size == 1)
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"reasoning_content":"private reason","tool_calls":[{"id":"t1","type":"function","function":{"name":"look","arguments":"{}"}},{"id":"t2","type":"function","function":{"name":"look","arguments":"{}"}}]}}],"usage":{"prompt_tokens":8,"completion_tokens":3,"total_tokens":11}}"""
            else if (bodies.size == 2)
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"reasoning_content":"retry reason","tool_calls":[{"id":"t3","type":"function","function":{"name":"look","arguments":"{}"}}]}}]}"""
            else """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"screen received"}}],"usage":{"prompt_tokens":20,"completion_tokens":4,"total_tokens":24}}""")
        }.use { endpoint ->
            endpoint.api("openai").run("my-model", "obey", "inspect", tools, { name, args ->
                calls += name to args
                when (calls.size) {
                    1 -> toolResult
                    2 -> obj("""{"isError":true,"content":[{"type":"text","text":"permission denied"}]}""")
                    else -> obj("""{"isError":false,"content":[{"type":"text","text":"permission granted"}]}""")
                }
            }, { visible.append(it) }, { usage += it })
        }
        assertEquals(List(3) { "/test/v1/chat/completions" }, paths)
        assertEquals(List(3) { "look" to obj("{}") }, calls)
        assertEquals("screen received", visible.toString())
        assertEquals("my-model", bodies[0]["model"]!!.jsonPrimitive.content)
        for (key in listOf("top_p", "temperature", "max_tokens", "max_completion_tokens")) assertNull(bodies[0][key])
        assertEquals(obj("""{"type":"function","function":{"name":"look","description":"Read screen","parameters":{"type":"object","properties":{}}}}"""), bodies[0]["tools"]!!.jsonArray.single())
        val messages = bodies[1].getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool", "tool", "user"), messages.map { it["role"]!!.jsonPrimitive.content })
        assertEquals("obey", messages[0]["content"]!!.jsonPrimitive.content)
        assertEquals("private reason", messages[2]["reasoning_content"]!!.jsonPrimitive.content)
        val finalHistory = bodies[2].getValue("messages").jsonArray
        assertEquals("private reason", finalHistory[2].jsonObject["reasoning_content"]!!.jsonPrimitive.content)
        assertEquals("retry reason", finalHistory[6].jsonObject["reasoning_content"]!!.jsonPrimitive.content)
        assertEquals("t1", messages[3]["tool_call_id"]!!.jsonPrimitive.content)
        assertTrue(messages[3]["content"]!!.jsonPrimitive.content.contains("screen-7"))
        assertEquals("t2", messages[4]["tool_call_id"]!!.jsonPrimitive.content)
        assertTrue(messages[4]["content"]!!.jsonPrimitive.content.contains("permission denied"))
        val img = messages[5]["content"]!!.jsonArray.map { it.jsonObject }.single { it["type"] == JsonPrimitive("image_url") }
        assertEquals("data:image/png;base64,AQID", img["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals(24, usage.last()["last"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int)
        assertEquals(35, usage.last()["total"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int)
    }

    @Test fun anthropicReturnsUnchangedAssistantBlocksAndNestedImageResult() = runBlocking {
        val bodies = mutableListOf<JsonObject>()
        val paths = mutableListOf<String>()
        val usage = mutableListOf<JsonObject>()
        val visible = StringBuilder()
        val blocks = """[{"type":"thinking","thinking":"internal","signature":"signed"},{"type":"text","text":"checking"},{"type":"tool_use","id":"t1","name":"look","input":{}}]"""
        Endpoint { http ->
            paths += http.requestURI.path
            bodies += obj(http.requestBody.reader().readText())
            http.reply(if (bodies.size == 1) """{"stop_reason":"tool_use","content":$blocks,"usage":{"input_tokens":8,"cache_read_input_tokens":3,"cache_creation_input_tokens":1,"output_tokens":2}}"""
                else """{"stop_reason":"end_turn","content":[{"type":"text","text":"done"},{"type":"text","text":"ready"}]}""")
        }.use { endpoint ->
            endpoint.api("anthropic").run("claude-test", "rule", "inspect", tools, { _, _ -> toolResult }, { visible.append(it) }, { usage += it })
        }
        assertEquals(listOf("/test/v1/messages", "/test/v1/messages"), paths)
        assertEquals("rule", bodies[0]["system"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(4096), bodies[0]["max_tokens"])
        assertNull(bodies[0]["temperature"])
        assertNull(bodies[0]["top_p"])
        assertEquals(tools.single().jsonObject["inputSchema"], bodies[0]["tools"]!!.jsonArray.single().jsonObject["input_schema"])
        val messages = bodies[1]["messages"]!!.jsonArray
        assertEquals(Json.parseToJsonElement(blocks), messages[1].jsonObject["content"])
        val result = messages[2].jsonObject["content"]!!.jsonArray.single().jsonObject
        assertEquals("t1", result["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals(obj("""{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AQID"}}"""), result["content"]!!.jsonArray[1])
        assertEquals("checking\n\ndone\n\nready", visible.toString())
        assertEquals(14, usage.single()["last"]!!.jsonObject["totalTokens"]!!.jsonPrimitive.int)
    }

    @Test fun emptyEndTurnAfterSuccessfulCompletionToolCanFinish() = runBlocking {
        var turns = 0
        var completed = false
        Endpoint { http ->
            turns++
            http.reply(if (turns == 1)
                """{"stop_reason":"tool_use","content":[{"type":"tool_use","id":"finish","name":"finish_task","input":{"summary":"verified"}}]}"""
            else """{"stop_reason":"end_turn","content":[]}""")
        }.use { endpoint ->
            val controls = Json.parseToJsonElement("""[{"name":"finish_task","inputSchema":{"type":"object"}}]""").jsonArray
            endpoint.api("anthropic").run("claude-test", "", "check", controls, { name, args ->
                completed = name == "finish_task" && args["summary"] == JsonPrimitive("verified")
                obj("""{"isError":false,"content":[{"type":"text","text":"verified"}]}""")
            }, {}, {})
        }
        assertTrue(completed)
        assertEquals(2, turns)
    }

    @Test fun reportsImageRejectionWithoutPretendingModelSawTheScreen() = runBlocking {
        var turns = 0
        val output = StringBuilder()
        Endpoint { http ->
            turns++
            if (turns == 1) http.reply("""{"stop_reason":"tool_use","content":[{"type":"tool_use","id":"t1","name":"look","input":{}}]}""")
            else http.reply("""{"error":{"message":"echoed local-secret"}}""", 400)
        }.use { endpoint ->
            val error = runCatching {
                endpoint.api("anthropic").run("text-only", "", "look", tools, { _, _ -> toolResult }, { output.append(it) }, {})
            }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("400"))
            assertTrue(error?.message.orEmpty().contains("图像"))
            assertFalse(error?.message.orEmpty().contains("local-secret"))
            assertEquals("", output.toString())
        }
    }

    @Test fun refusalToRunOneToolCannotBeMaskedByAnotherToolsSuccess() = runBlocking {
        var turns = 0
        Endpoint { http ->
            turns++
            http.reply(if (turns == 1)
                """{"stop_reason":"tool_use","content":[{"type":"tool_use","id":"a","name":"look","input":{"target":"denied"}},{"type":"tool_use","id":"b","name":"look","input":{"target":"allowed"}}]}"""
            else """{"stop_reason":"end_turn","content":[{"type":"text","text":"done"}]}""")
        }.use { endpoint ->
            val error = runCatching {
                endpoint.api("anthropic").run("claude-test", "", "inspect", tools, { _, args ->
                    if (args["target"] == JsonPrimitive("denied")) obj("""{"isError":true,"content":[]}""") else toolResult
                }, {}, {})
            }.exceptionOrNull()
            assertEquals(setOf("look"), (error as? UnresolvedPhoneCalls)?.tools)
        }
    }

    @Test fun refusesRedirectAndHidesKeyInErrors() = runBlocking {
        for (protocol in listOf("anthropic", "openai")) {
            var forwarded = false
            Endpoint { redirected -> forwarded = true; redirected.reply("""{"data":[]}""") }.use { elsewhere ->
                Endpoint { request ->
                    request.responseHeaders.add("Location", elsewhere.url)
                    request.reply("provider echoed local-secret", 307)
                }.use { endpoint ->
                    val failure = runCatching { endpoint.api(protocol).models() }.exceptionOrNull()
                    assertNotNull(failure)
                    assertTrue(failure!!.message.orEmpty().contains("307"))
                    assertFalse(failure.message.orEmpty().contains("local-secret"))
                    assertFalse(forwarded)
                }
            }
        }
        assertFalse(ApiConnection("https://example.com", "openai", "local-secret").toString().contains("local-secret"))
        assertTrue(runCatching { ProviderApi(ApiConnection("http://example.com", "openai", "local-secret")).models() }.isFailure)
    }

    @Test fun cancelPendingModelRequestWithoutWaitingForNetworkTimeout() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        Endpoint { _ -> started.complete(Unit); release.await(8, TimeUnit.SECONDS) }.use { endpoint ->
            try {
                val job = launch { endpoint.api("openai").models() }
                withTimeout(3_000) { started.await() }
                withTimeout(2_000) { job.cancelAndJoin() }
                assertTrue(job.isCancelled)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun cancellationDuringConnectClosesTheEstablishedSocketAndErrorsReachTheCaller() = runBlocking {
        val account = ApiConnection("http://127.0.0.1", "openai", "")
        val started = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val provider = ProviderApi(account) { url ->
            object : HttpURLConnection(url) {
                override fun connect() { started.complete(Unit); check(release.await(5, TimeUnit.SECONDS)) }
                override fun disconnect() { disconnected.complete(Unit) }
                override fun usingProxy() = false
            }
        }
        val job = launch { provider.models() }
        try {
            withTimeout(2000) { started.await(); job.cancelAndJoin() }
            assertFalse(disconnected.isCompleted)
        } finally { release.countDown() }
        withTimeout(2000) { disconnected.await() }

        val broken = ProviderApi(account) { url ->
            object : HttpURLConnection(url) {
                override fun connect(): Unit = throw AssertionError("test failure")
                override fun disconnect() {}
                override fun usingProxy() = false
            }
        }
        val error = withTimeout(2000) { runCatching { broken.models() }.exceptionOrNull() }
        assertTrue(error is AssertionError)
    }

    @Test fun cancelWhileToolIsWaitingBeforeDispatchingTheNextCall() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var calls = 0
        Endpoint { http ->
            http.reply("""{"stop_reason":"tool_use","content":[{"type":"tool_use","id":"a","name":"look","input":{}},{"type":"tool_use","id":"b","name":"look","input":{}}]}""")
        }.use { endpoint ->
            try {
                val job = launch {
                    endpoint.api("anthropic").run("claude-test", "", "inspect", tools, { _, _ ->
                        calls++
                        started.complete(Unit)
                        release.await(8, TimeUnit.SECONDS)
                        toolResult
                    }, {}, {})
                }
                withTimeout(3_000) { started.await() }
                withTimeout(2_000) { job.cancelAndJoin() }
                assertEquals(1, calls)
            } finally {
                release.countDown()
            }
        }
    }
}
