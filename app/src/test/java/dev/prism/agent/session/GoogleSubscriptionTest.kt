package dev.prism.agent.session

import kotlinx.serialization.json.*
import dev.prism.agent.tools.phoneToolNames
import org.junit.Assert.*
import org.junit.Test

class GoogleSubscriptionTest {
    @Test fun selectsNativeMaxOrXhighWithAnAlwaysOnUltraRule() {
        for (effort in phoneEfforts + "default") {
            val route = GoogleModelCatalog(listOf("google-model")).resolve("google-model", effort)
            val flags = googleRunArguments(route, "thread")
            assertTrue("--model=google-model" in flags && "--conversation=thread" in flags)
            val expected = when (effort) { "default" -> listOf("--effort=medium"); "ultra" -> listOf("--effort=xhigh"); else -> listOf("--effort=$effort") }
            assertEquals(expected, flags.filter { it.startsWith("--effort=") })
            val rule = googleSystemRule(effort)
            assertTrue(rule.startsWith("---\ntrigger: always_on\n---\n\n" + PHONE_INSTRUCTIONS))
            assertEquals(effort == "ultra", "主动使用可用的子代理" in rule)
            assertEquals(effort == "max", "主代理独立推理" in rule)
        }
        assertEquals("medium", taskEffort("chatgpt", null))
        assertEquals("medium", taskEffort("chatgpt", "default"))
        assertEquals("medium", taskEffort("gemini", null))
        assertEquals("medium", taskEffort("gemini", "default"))
        assertEquals("default", taskEffort("claude", "ultra"))
    }
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    @Test fun routesEachAccountFamilyToAnExactAdvertisedVariantOnNewAndResumedTurns() {
        val ids = listOf("gemini-4-neon-medium", "gemini-4-hydrogen-low", "gemini-4-neon-high", "gemini-4-neon-xhigh",
            "gemini-4-neon-medium", "gemini-4-preview", "other-high")
        val catalog = GoogleModelCatalog(ids)
        assertEquals(listOf("gemini-4-neon", "gemini-4-hydrogen", "gemini-4-preview", "other-high"), catalog.models)
        assertEquals(json("""{"medium":"gemini-4-neon-medium","high":"gemini-4-neon-high","xhigh":"gemini-4-neon-xhigh"}"""),
            catalog.variants()["gemini-4-neon"])
        assertFalse("other-high" in catalog.variants())
        for (selection in listOf("gemini-4-neon", "gemini-4-neon-medium")) {
            val route = catalog.resolve(selection, "high")
            for (thread in listOf(null, "old-thread")) {
                val args = googleRunArguments(route, thread)
                assertTrue("--model=gemini-4-neon-high" in args)
                assertFalse(args.any { it.startsWith("--effort=") })
                assertEquals(thread != null, "--conversation=old-thread" in args)
            }
        }
        val ultra = catalog.resolve("gemini-4-neon", "ultra")
        assertEquals("gemini-4-neon-xhigh", ultra.model)
        assertTrue("主动使用可用的子代理" in googleSystemRule(ultra.effort))
        assertEquals("gemini-4-neon-medium", catalog.resolve("gemini-4-neon", "default").model)
        assertEquals("gemini-4-hydrogen-low", catalog.resolve("gemini-4-hydrogen", "default").model)
        assertThrows(IllegalStateException::class.java) { catalog.resolve("gemini-4-neon", "low") }
        assertThrows(IllegalStateException::class.java) { catalog.resolve("gemini-4-missing", "medium") }
    }

    @Test fun prefersExactVariantOverGenericCliEffortAndSendsAnExplicitLevelOnTheBase() {
        val family = "gemini-4-neon"
        val models = GoogleModelCatalog(listOf("$family-high", family))
        assertEquals(JsonPrimitive(family), models.variants()[family]!!.jsonObject["default"])
        assertEquals(GoogleModelRoute(family, "medium", "medium"), models.resolve(family, "default"))
        assertEquals(GoogleModelRoute("$family-high", "high", null), models.resolve(family, "high"))
        assertEquals(GoogleModelRoute(family, "ultra", "xhigh"), models.resolve(family, "ultra"))
    }

    @Test fun migratesLegacyAutomaticToAnAvailableConcreteLevelWithoutChangingExplicitRequests() {
        val family = "gemini-4-neon"
        val catalog = GoogleModelCatalog(listOf("$family-xhigh", "$family-high", "$family-low"))
        for (stored in listOf(null, "default", "auto")) {
            assertEquals(GoogleModelRoute("$family-low", "low", null), catalog.resolve(family, stored))
            assertEquals(GoogleModelRoute("$family-high", "high", null), catalog.resolve("$family-high", stored))
            assertEquals(GoogleModelRoute("$family-low", "low", null), catalog.resolve("$family-medium", stored))
        }
        assertThrows(IllegalStateException::class.java) { catalog.resolve("$family-high", "medium") }
    }

    @Test fun acceptsOnlyGoogleGeneratedBrowserRoutes() {
        val url = "https://accounts.google.com/o/oauth2/auth?state=test"
        assertEquals(url, googleLoginUrl("   $url "))
        for (untrusted in listOf("http://accounts.google.com/o/oauth2/auth", "https://accounts.google.com.other/o/oauth2/auth",
            "https://accounts.google.com@other/o/oauth2/auth", "https://other@accounts.google.com/o/oauth2/auth", "https://accounts.google.com/test"))
            assertNull(googleLoginUrl(untrusted))
    }

    @Test fun takesExactAccountSpecificModelIdsFromCliCommandEnvelope() {
        val output = """{"status":"SUCCESS","response":"display text","command":{"name":"models","data":{"models":[{"id":"example-a","label":"Example A"},{"id":"example-b"},{"id":"example-a"}]}}}"""
        assertEquals(listOf("example-a", "example-b"), googleModels(output))
        assertThrows(IllegalStateException::class.java) { googleModels("""{"status":"ERROR"}""") }
        assertTrue(googleFailure("Please sign in to view available models", "error") is GoogleSignInRequired)
        assertFalse(googleFailure("network timeout", "error") is GoogleSignInRequired)
    }

    @Test fun exposesOnlyLocalAuthenticatedMcpAndRestrictsHeadlessPermissions() {
        val config = googleMcpConfig("http://127.0.0.1:5999/mcp", "test-token")
        assertEquals(setOf("prism"), config["mcpServers"]!!.jsonObject.keys)
        val server = config["mcpServers"]!!.jsonObject["prism"]!!.jsonObject
        assertEquals("Bearer test-token", server["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content)
        val tools = server["tools"]!!.jsonObject
        assertEquals(phoneToolNames, tools.keys)
        assertTrue(tools.values.all { it.jsonObject["eager"] == JsonPrimitive(true) })
        for (url in listOf("http://127.0.0.1:0/mcp", "https://other/mcp", "http://127.0.0.1:99@m.example/mcp"))
            assertThrows(IllegalArgumentException::class.java) { googleMcpConfig(url, "test1") }
        assertThrows(IllegalArgumentException::class.java) { googleMcpConfig("http://127.0.0.1:99/mcp", "x\nother") }
        val permissions = googleSettings["permissions"]!!.jsonObject
        assertEquals(listOf(JsonPrimitive("mcp(prism/*)")), permissions["allow"]!!.jsonArray.toList())
        assertTrue(JsonPrimitive("command(*)") in permissions["deny"]!!.jsonArray)
        assertEquals(JsonPrimitive(false), googleSettings["useG1Credits"])
    }

    @Test fun streamForwardsThreadAndTextOnceAndOnlyMeasuredUsage() {
        val text = StringBuilder()
        val threads = mutableListOf<String>()
        val usages = mutableListOf<JsonObject>()
        val turn = GoogleTurn({ text.append(it) }, {}, threads::add, usages::add)
        turn.accept(json("""{"event":"init","conversation_id":"thread","init":{}}"""))
        turn.accept(json("""{"event":"step_update","step_update":{"conversation_id":"thread","step_type":"agent_response","state":"DONE","text_delta":"part"}}"""))
        turn.accept(json("""{"event":"result","result":{"status":"SUCCESS","conversation_id":"thread","response":"part two","usage":{"input_tokens":21,"cache_read_tokens":11,"output_tokens":-1,"total_tokens":25}}}"""))
        turn.finish()
        assertEquals("part two", text.toString())
        assertEquals(listOf("thread"), threads)
        val expected = json("""{"inputTokens":21,"cachedInputTokens":11,"totalTokens":25}""")
        assertEquals(expected, usages.single()["last"])
        assertEquals(expected, usages.single()["total"])
    }

    @Test fun incompleteAndErroredStreamsDoNotReportSuccessOrPropagatePrivateDiagnostics() {
        val turn = GoogleTurn({}, {}, {}, {})
        assertThrows(IllegalStateException::class.java) { turn.finish() }
        turn.accept(json("""{"event":"result","result":{"status":"ERROR","error":"invalid_grant secret-value"}}"""))
        val error = assertThrows(GoogleSignInRequired::class.java) { turn.finish() }
        assertFalse(error.message.orEmpty().contains("secret"))
    }

    @Test fun malformedJsonDoesNotLeakRawCliOutputOrReportPartialTaskSuccess() {
        val invalid = """{"private-test-value":"""
        assertEquals("Google 模型列表格式异常。", assertThrows(IllegalStateException::class.java) { googleModels(invalid) }.message)
        val turn = GoogleTurn({}, {}, {}, {})
        turn.acceptLine(invalid)
        turn.acceptLine("""{"event":"result","result":{"status":"SUCCESS"}}""")
        assertEquals("Antigravity 返回的任务记录不完整，请核对进展后重试。",
            assertThrows(IllegalStateException::class.java) { turn.finish() }.message)
    }

    @Test fun failedPhoneToolSurvivesCompletionAndClearsOnSuccessfulRetry() {
        val turn = GoogleTurn({}, {}, {}, {})
        val common = """"name":"mcp_prism_device_status","parameters":{}"""
        fun update(details: String) = json("""{"event":"step_update","step_update":{"state":"DONE","step_type":"tool","tool_info":{$details}}}""")
        turn.accept(update("""$common,"error":{"message":"denied"}"""))
        turn.accept(json("""{"event":"result","result":{"status":"SUCCESS","response":"done"}}"""))
        assertEquals(setOf("device_status"), assertThrows(UnresolvedPhoneCalls::class.java) { turn.finish() }.tools)
        turn.accept(update(common))
        turn.finish()
    }

    @Test fun keepsAFinalAnswerDeliveredOnlyInTheResultAfterAProgressMessage() {
        val text = StringBuilder()
        val turn = GoogleTurn({ text.append(it) }, {}, {}, {})
        turn.accept(json("""{"event":"step_update","step_update":{"step_type":"agent_response","step_index":1,"text_delta":"Checking the calendar."}}"""))
        turn.accept(json("""{"event":"result","result":{"status":"SUCCESS","response":"The event is tomorrow."}}"""))
        turn.finish()
        assertEquals("Checking the calendar.\n\nThe event is tomorrow.", text.toString())
    }

    @Test fun aToolSeparatesTextMessagesEvenWhenStepIdsAreMissing() {
        val text = StringBuilder()
        val turn = GoogleTurn({ text.append(it) }, {}, {}, {})
        fun update(step: String) = turn.accept(json("""{"event":"step_update","step_update":{$step}}"""))
        update(""""step_type":"agent_response","text_delta":"先核对"""")
        update(""""step_type":"tool","state":"ACTIVE"""")
        update(""""step_type":"agent_response","text_delta":"已经"""")
        update(""""step_type":"agent_response","text_delta":"核对"""")
        turn.accept(json("""{"event":"result","result":{"status":"SUCCESS","response":"已经核对"}}"""))
        turn.finish()
        assertEquals("先核对\n\n已经核对", text.toString())
    }
}
