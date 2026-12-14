package dev.prism.agent.session

import dev.prism.agent.tools.ScreenReference
import dev.prism.agent.runtime.checkAppServerHandshake

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CodexSessionTest {
    @Test fun discoveredDisplayNamesStaySeparateFromCodexRequestIds() = runBlocking {
        val child = ScriptedProcess()
        child.handle = { method, req -> when (method) {
            "model/list" -> child.reply(req, """{"data":[{"id":"catalog-entry","model":"gpt-6.1-terra","displayName":"GPT 6.1 Terra"},{"id":"gpt-6.2-sol"}]}""")
            "turn/start" -> { child.reply(req, ACCEPT); child.done("completed") }
        } }
        CodexSession({ child }, {}, {}).use { session ->
            assertEquals(mapOf("gpt-6.1-terra" to "GPT 6.1 Terra","gpt-6.2-sol" to null), session.models())
            session.runTask("test", null, model = "gpt-6.1-terra") {}
            assertEquals("gpt-6.1-terra",child.params("turn/start").getValue("model").jsonPrimitive.content)
        }
    }
    @Test fun profileInstructionsReachBothNewAndResumedCodexThreads() = runBlocking {
        for (previous in listOf(null, "thread")) {
            val child = ScriptedProcess()
            child.handle = { method, req -> if (method == "turn/start") {
                child.reply(req, ACCEPT); child.done("completed")
            } }
            CodexSession({ child }, {}, {}).use { session ->
                session.runTask("test", previous, agentInstructions = "\nprofile") {}
                val thread = child.params(if (previous == null) "thread/start" else "thread/resume")
                assertEquals(PHONE_INSTRUCTIONS + "\nprofile", thread.getValue("developerInstructions").jsonPrimitive.content)
            }
        }
    }
    @Test fun legacyAutomaticPreferenceSendsMediumOnBothNewAndResumedTurns() = runBlocking {
        for (previous in listOf(null, "thread")) {
            val child = ScriptedProcess()
            child.handle = { method, req -> when (method) {
                "model/list" -> child.reply(req, """{"data":[{"model":"$PHONE_MODEL","defaultReasoningEffort":"high"}]}""")
                "turn/start" -> { child.reply(req, ACCEPT); child.done("completed") }
            } }
            CodexSession({ child }, {}, {}).use { session ->
                session.runTask("test", previous, effort = "default") {}
                val thread = child.params(if (previous == null) "thread/start" else "thread/resume")
                assertEquals("medium", thread.getValue("config").jsonObject["model_reasoning_effort"]?.jsonPrimitive?.content)
                assertEquals("medium", child.params("turn/start")["effort"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test fun maxAndUltraReachNativeCodexForNewAndResumedTurns() = runBlocking {
        for (effort in listOf("max", "ultra")) for (previous in listOf(null, "thread")) {
            val child = ScriptedProcess()
            child.handle = { method, req -> when (method) {
                "model/list" -> child.reply(req, """{"data":[{"model":"$PHONE_MODEL","supportedReasoningEfforts":[{"reasoningEffort":"max"},{"reasoningEffort":"ultra"}]}]}""")
                "turn/start" -> { child.reply(req, ACCEPT); child.done("completed") }
            } }
            CodexSession({ child }, {}, {}).use { session ->
                session.runTask("test", previous, effort = effort) {}
                val thread = child.params(if (previous == null) "thread/start" else "thread/resume")
                assertEquals(effort, thread.getValue("config").jsonObject.getValue("model_reasoning_effort").jsonPrimitive.content)
                assertEquals(PHONE_INSTRUCTIONS, thread.getValue("developerInstructions").jsonPrimitive.content)
                assertEquals(effort, child.params("turn/start").getValue("effort").jsonPrimitive.content)
            }
        }
    }

    @Test fun unsupportedUltraDoesNotStartALowerEffortTurn() = runBlocking {
        val child = ScriptedProcess()
        child.handle = { method, req -> if (method == "model/list")
            child.reply(req, """{"data":[{"model":"$PHONE_MODEL","supportedReasoningEfforts":[{"reasoningEffort":"max"}]}]}""")
        }
        CodexSession({ child }, {}, {}).use { session ->
            val failure = runCatching { session.runTask("test", null, effort = "ultra") {} }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("不提供 ultra"))
            assertFalse("turn/start" in child.methods)
        }
    }
    @Test fun opticalWorkspaceUsesTheSelectedEffortAndOnlyReceivesUsageForItsOwnTurn() = runBlocking {
        val child = ScriptedProcess()
        child.handle = { method, req -> if (method == "turn/start") {
            child.reply(req, ACCEPT)
            for (turn in listOf("other", "t")) child.notify("thread/tokenUsage/updated",
                """{"threadId":"thread","turnId":"$turn","tokenUsage":{"total":{"outputTokens":7}}}""")
            child.done("completed")
        } }
        val seen = mutableListOf<JsonObject>()
        CodexSession({ child }, {}, {}).use { session ->
            session.runTask("查询", null, effort = "low", onUsage = { seen += it }) {}
            assertEquals("low", child.params("turn/start")["effort"]?.jsonPrimitive?.content)
            assertEquals("low", child.params("thread/start")["config"]?.jsonObject?.get("model_reasoning_effort")?.jsonPrimitive?.content)
            assertEquals("7", seen.single()["total"]?.jsonObject?.get("outputTokens")?.jsonPrimitive?.content)
        }
    }

    @Test fun refusesMissingApiKeyAndExternalAccounts() = runBlocking {
        for (account in listOf("null", """{"type":"apiKey","planType":"plus"}""", """{"type":"amazonBedrock"}""",
            """{"type":"chatgptAuthTokens"}""", """{"type":"unexpected"}""")) {
            val child = ScriptedProcess(account = account)
            CodexSession({ child }, {}, {}).use { session ->
                assertFalse(session.connect())
                assertEquals(null, session.safePlanLabel)
                assertTrue(runCatching { session.runTask("ping", null) {} }.isFailure)
                assertFalse("turn/start" in child.methods)
            }
        }
    }

    @Test fun chatGptAccountsCanStartTurnsRegardlessOfPlanMetadata() = runBlocking {
        for ((account, label) in listOf(
            """{"type":"chatgpt"}""" to null,
            """{"type":"chatgpt","planType":null}""" to null,
            """{"type":"chatgpt","planType":"unknown"}""" to null,
            """{"type":"chatgpt","planType":"Bearer PRIVATE"}""" to null,
            """{"type":"chatgpt","planType":"free"}""" to "Free",
            PLUS to "Plus",
            """{"type":"chatgpt","planType":"pro"}""" to "Pro",
        )) {
            val child = ScriptedProcess(account = account)
            child.handle = { method, req ->
                if (method == "turn/start") {
                    child.reply(req, ACCEPT)
                    child.done("completed")
                }
            }
            CodexSession({ child }, {}, {}).use { session ->
                assertTrue(session.connect())
                assertEquals(label, session.safePlanLabel)
                session.runTask("hi", null) {}
                child.account = """{"type":"apiKey"}"""
                assertFalse(session.connect())
                assertEquals(null, session.safePlanLabel)
            }
        }
    }

    @Test fun browserCompletionMayPrecedeStartResponseAndAccountIsReread() = runBlocking {
        val child = ScriptedProcess(account = "null")
        child.handle = { method, req ->
            if (method == "account/login/start") {
                child.notify("account/login/completed", """{"loginId":"older","success":false}""")
                child.notify("account/login/completed", """{"success":true}""")
                child.account = PLUS
                child.reply(req, """{"type":"chatgpt","loginId":"new","authUrl":"https://auth.openai.com/example"}""")
            }
        }
        CodexSession({ child }, {}, {}).use { session ->
            assertFalse(session.connect())
            var opened = ""
            session.login { opened = it }
            assertEquals("https://auth.openai.com/example", opened)
            assertEquals(2, child.methods.count { it == "account/read" })
            assertEquals(1, child.methods.count { it == "initialize" })
        }
    }

    @Test fun successfulBrowserLoginWaitsBrieflyForAccountReadToCatchUp() = runBlocking {
        val child = ScriptedProcess()
        child.handle = { method, req ->
            if (method == "account/login/start") {
                child.notify("account/login/completed", """{"loginId":"new","success":true}""")
                child.reply(req, """{"type":"chatgpt","loginId":"new","authUrl":"https://auth.openai.com/example"}""")
            }
        }
        val pending = ArrayDeque(listOf("null", """{"type":"chatgpt"}"""))
        child.accountOnRead = { pending.removeFirst() }
        CodexSession({ child }, {}, {}).use { session ->
            withTimeout(5_000) { session.login {} }
            assertEquals(2, child.methods.count { it == "account/read" })
            assertEquals(null, session.safePlanLabel)
        }
    }

    @Test fun residentConnectionServesNewAndResumedTasksAndDetectsIdleExit() = runBlocking {
        val child = ScriptedProcess()
        var launches = 0
        child.handle = { method, req -> if (method == "turn/start") {
            child.reply(req, ACCEPT)
            child.done("completed")
        } }
        CodexSession({ launches++; child }, {}, {}).use { session ->
            assertTrue(session.connect())
            assertTrue(session.connected)
            assertFalse("turn/start" in child.methods)
            session.runTask("first", null) {}
            session.runTask("follow up", "thread") {}
            assertEquals(1, launches)
            assertEquals(1, child.methods.count { it == "initialize" })
            assertEquals(2, child.methods.count { it == "turn/start" })
            assertTrue(session.connected)
            child.disconnect()
            withTimeout(5_000) { session.awaitDisconnect() }
            assertFalse(session.connected)
        }
    }

    @Test fun shortTurnCanFinishBeforeItsStartResponseAndReplayDoesNotDuplicateText() = runBlocking {
        val child = ScriptedProcess()
        val text = StringBuilder()
        child.handle = { method, req ->
            if (method == "turn/start") {
                child.delta("stale", "old")
                child.done("failed", turn = "old")
                child.delta("收到", "t")
                val message = """{"id":"m","type":"agentMessage","text":"收到了"}"""
                child.item(message)
                child.done("completed", items = """[$message,{"id":"m2","type":"agentMessage","text":"！"}]""")
                child.reply(req, ACCEPT)
            }
        }
        CodexSession({ child }, { text.append(it) }, {}).use { session ->
            session.runTask("继续", "thread") { assertEquals("thread", it) }
            assertEquals("收到了\n\n！", text.toString())
            assertTrue("thread/resume" in child.methods)
            assertFalse("thread/start" in child.methods)
            assertEquals("gpt-6.2-sol", child.params("thread/resume")["model"]?.jsonPrimitive?.content)
            assertEquals("gpt-6.2-sol", child.params("turn/start")["model"]?.jsonPrimitive?.content)
            assertEquals("medium", child.params("turn/start")["effort"]?.jsonPrimitive?.content)
            assertEquals("[]", child.params("turn/start")["environments"].toString())
        }
    }

    @Test fun missingRolloutForRequestedThreadStartsReplacementBeforeSendingTask() = runBlocking {
        val child = ScriptedProcess(resumeError = -32600L to "no rollout found for thread id $OLD_THREAD")
        val replacements = mutableListOf<String>()
        child.handle = { method, req ->
            if (method == "turn/start") {
                assertEquals(listOf("thread"), replacements)
                assertEquals("thread", req.getValue("params").jsonObject.getValue("threadId").jsonPrimitive.content)
                child.reply(req, ACCEPT)
                child.done("completed")
            }
        }
        CodexSession({ child }, {}, {}).use { session ->
            session.runTask("继续原始任务，回读现有事件 42", OLD_THREAD, recoveryPrefix = "初始预设\n") { replacements.add(it) }
            assertEquals(listOf("thread/resume", "thread/start", "turn/start"),
                child.methods.filter { it.startsWith("thread/") || it == "turn/start" })
            assertTrue(child.params("turn/start").getValue("input").toString().contains("回读现有事件 42"))
            assertTrue(child.params("turn/start").getValue("input").toString().contains("初始预设"))
        }
    }

    @Test fun otherResumeErrorsAreRedactedAndCannotReplaceThread() = runBlocking {
        val message = "no rollout found for thread id $OLD_THREAD"
        for ((requested, code, reason) in listOf(
            Triple(OLD_THREAD, -32600L, "no rollout found for thread id 00000000-0000-7000-8000-000000000001"),
            Triple(OLD_THREAD, -32600L, "$message (sensitive diagnostic)"),
            Triple(OLD_THREAD, -32603L, message),
            Triple("invalid", -32600L, "no rollout found for thread id invalid"),
        )) {
            val child = ScriptedProcess(resumeError = code to reason)
            CodexSession({ child }, {}, {}).use { session ->
                val result = runCatching { session.runTask("恢复", requested) { error("unexpected replacement") } }
                assertEquals("Codex 请求 thread/resume 失败（$code）", result.exceptionOrNull()?.message)
                assertFalse("thread/start" in child.methods || "turn/start" in child.methods)
            }
        }
    }

    @Test fun toolFailureAndFailedTurnCannotBecomeSuccess() = runBlocking {
        for (failTool in listOf(true, false)) {
            val child = ScriptedProcess()
            child.handle = { method, req ->
                if (method == "turn/start") {
                    child.reply(req, ACCEPT)
                    if (failTool) child.item("""{"id":"tool","type":"mcpToolCall","status":"failed"}""")
                    child.done(if (failTool) "completed" else "failed")
                }
            }
            CodexSession({ child }, {}, {}).use { session ->
                assertTrue(runCatching { session.runTask("执行", null) {} }.exceptionOrNull() is IllegalStateException)
                assertEquals("[]", child.params("thread/start")["environments"].toString())
            }
        }
    }

    @Test fun correctedArgumentsForSameReminderRecoverFailedTool() = runBlocking {
        val failed = toolItem("attempt1", "create_calendar_reminder", """{"start":"bad"}""", "failed")
        val corrected = toolItem("attempt2", "create_calendar_reminder",
            """{"operationKey":"primary","start":"2026-12-01T12:00:00+08:00"}""", "completed")
        val readBack = toolItem("attempt3", "read_calendar_reminder", """{"eventId":41}""", "completed")
        assertTrue(runToolSequence(failed, corrected, readBack).isSuccess)
    }

    @Test fun aWrittenGroupDigestCanSurviveAnUnneededFailedSwipe() = runBlocking {
        val swipe = toolItem("swipe", "swipe_screen", """{"snapshotId":"old","direction":"down"}""", "failed")
        val write = toolItem("saved", "write_artifact", """{"name":"群摘要","format":"txt"}""", "completed")
        val outcome = runToolSequence(swipe, write).exceptionOrNull() as UnresolvedPhoneCalls
        assertTrue(outcome.hasDeliveredDigest(requestedDigest = true, wroteFileThisTurn = true))
        assertFalse(outcome.hasDeliveredDigest(requestedDigest = true, wroteFileThisTurn = false))
        assertFalse(UnresolvedPhoneCalls(setOf("delete_calendar_event")).hasDeliveredDigest(true, true))
    }

    @Test fun unrelatedSuccessfulCallOrDifferentReminderCannotClearAFailure() = runBlocking {
        val failed = toolItem("a", "create_calendar_reminder", """{"operationKey":"essay"}""", "failed")
        val otherEvent = toolItem("b", "create_calendar_reminder", """{"operationKey":"lab"}""", "completed")
        val otherTool = toolItem("c", "read_calendar_reminder", """{"eventId":22}""", "completed")
        assertTrue(runToolSequence(failed, otherEvent, otherTool).isFailure)
        val failedRead = toolItem("d", "read_calendar_reminder", """{"eventId":21}""", "failed")
        assertTrue(runToolSequence(failedRead, otherTool).isFailure)
    }

    private fun toolItem(id: String, tool: String, arguments: String, status: String) =
        """{"type":"mcpToolCall","server":"prism","id":"$id","tool":"$tool","arguments":$arguments,"status":"$status"}"""

    @Test fun aDifferentFileFormatCannotResolveTheRequestedDeliverable() = runBlocking {
        val failed = toolItem("a", "write_artifact", """{"name":"摘要","format":"txt","content":""}""", "failed")
        val other = toolItem("b", "write_artifact", """{"name":"摘要","format":"docx","content":"正文"}""", "completed")
        val retry = toolItem("c", "write_artifact", """{"name":"摘要.txt","format":"TXT","content":"正文"}""", "completed")
        assertTrue(runToolSequence(failed, other).exceptionOrNull() is UnresolvedPhoneCalls)
        assertTrue(runToolSequence(failed, other, retry).isSuccess)
    }

    @Test fun anUnrelatedScreenActionCannotClearTheFailedAction() = runBlocking {
        val cases = listOf(
            Triple("tap_point", """{"snapshotId":"view1","x":10,"y":20}""", """{"snapshotId":"view1","x":80,"y":20}"""),
            Triple("swipe_screen", """{"snapshotId":"view1","direction":"up"}""", """{"snapshotId":"view1","direction":"down"}"""),
            Triple("scroll", """{"elementId":"a","direction":"forward"}""", """{"elementId":"b","direction":"forward"}"""),
        )
        for ((name, original, different) in cases) {
            val failed = toolItem("a", name, original, "failed")
            assertTrue(name, runToolSequence(failed, toolItem("b", name, different, "completed")).exceptionOrNull() is UnresolvedPhoneCalls)
            assertTrue(name, runToolSequence(failed, toolItem("c", name, original, "completed")).isSuccess)
        }
    }

    @Test fun aFreshReferenceMayRetryTheSameElementOnlyOnTheSameObservedPage() = runBlocking {
        val first = ScreenReference.next(null, 1)
        val refreshed = ScreenReference.next(first, 2)
        val otherPage = ScreenReference.next(null, 3)
        assertFalse(first == refreshed)
        fun tap(id: String, ref: String, index: Int, status: String) =
            toolItem(id, "tap_element", """{"elementId":"$ref.$index"}""", status)
        val failed = tap("a", first, 7, "failed")
        assertTrue(runToolSequence(failed, tap("b", otherPage, 7, "completed")).exceptionOrNull() is UnresolvedPhoneCalls)
        assertTrue(runToolSequence(failed, tap("c", refreshed, 8, "completed")).exceptionOrNull() is UnresolvedPhoneCalls)
        assertTrue(runToolSequence(failed, tap("d", refreshed, 7, "completed")).isSuccess)
    }

    private suspend fun runToolSequence(vararg items: String): Result<Unit> {
        val child = ScriptedProcess()
        child.handle = { method, req ->
            if (method == "turn/start") {
                child.reply(req, ACCEPT)
                items.forEach(child::item)
                child.done("completed", items = items.joinToString(",", "[", "]"))
            }
        }
        return CodexSession({ child }, {}, {}).use { session -> runCatching { session.runTask("提醒", null) {} } }
    }

    @Test fun transportDisconnectReleasesPendingCallsWithoutLoggingServerSecrets() = runBlocking {
        val child = ScriptedProcess()
        val sawRequest = CompletableDeferred<Unit>()
        child.handle = { method, _ -> if (method == "turn/start") sawRequest.complete(Unit) }
        CodexSession({ child }, {}, {}).use { session ->
            val error = async { runCatching { session.runTask("执行", null) {} }.exceptionOrNull() }
            withTimeout(5_000) {
                sawRequest.await()
                child.disconnect()
                assertEquals("Codex 子进程已断开（退出码 0）", error.await()?.message)
            }
        }
        val refused = ScriptedProcess()
        refused.handle = { method, req ->
            if (method == "turn/start") {
                refused.send("""{"id":${req["id"]},"error":{"code":-20,"message":"Bearer SECRET"}}""")
            }
        }
        CodexSession({ refused }, {}, {}).use { session ->
            assertEquals("Codex 请求 turn/start 失败（-20）",
                runCatching { session.runTask("执行", null) {} }.exceptionOrNull()?.message)
        }
    }

    @Test fun startupExitShowsOnlyKnownCodeAndDiagnosticCategory() = runBlocking {
        for ((line, expected) in listOf(
            "TOML parse error near https://example/?token=SECRET" to "配置解析",
            "No such file or directory: /private/SECRET" to "文件或依赖缺失",
            ("x".repeat(2046) + "DNS error for SECRET") to "网络连接",
            "Bearer SECRET" to null,
        )) {
            val child = ScriptedProcess(stderr = line, exit = 78)
            child.disconnect()
            CodexSession({ child }, {}, {}).use { session ->
                val error = withTimeout(5_000) { runCatching { session.connect() }.exceptionOrNull() }
                val suffix = expected?.let { "，错误提示涉及$it" }.orEmpty()
                assertEquals("Codex 子进程已断开（退出码 78$suffix）", error?.message)
            }
        }
    }

    @Test fun malformedStdoutKeepsItsProtocolErrorEvenWithStderrHint() = runBlocking {
        val child = ScriptedProcess(stderr = "permission denied: SECRET", exit = 9)
        child.send("not a JSON message")
        child.disconnect()
        CodexSession({ child }, {}, {}).use { session ->
            val error = withTimeout(5_000) { runCatching { session.connect() }.exceptionOrNull() }
            assertEquals("Codex 输出了无效的协议消息", error?.message)
        }
    }

    @Test fun stopInterruptsAcceptedTurnAndDoesNotFinishAtAcknowledgement() = runBlocking {
        val child = ScriptedProcess()
        val accepted = CompletableDeferred<Unit>()
        child.handle = { method, req ->
            when (method) {
                "turn/start" -> child.reply(req, ACCEPT)
                "turn/interrupt" -> {
                    child.reply(req, "{}")
                    child.done("interrupted")
                }
            }
        }
        CodexSession({ child }, {}, { if (it == "Codex 正在执行任务") accepted.complete(Unit) }).use { session ->
            val run = async { runCatching { session.runTask("执行", null) {} } }
            withTimeout(5_000) {
                accepted.await()
                assertFalse(run.isCompleted)
                session.cancel()
                assertTrue(run.await().exceptionOrNull() is CancellationException)
                assertEquals("t", child.params("turn/interrupt")["turnId"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test fun cancellingAStopWhileItsPipeWriteIsBlockedDestroysTheChildBeforeJoining() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val child = ScriptedProcess(onDestroy = { release.countDown() })
        child.handle = { method, req ->
            when (method) {
                "turn/start" -> child.reply(req, ACCEPT)
                "turn/interrupt" -> {
                    writing.complete(Unit)
                    check(release.await(8, TimeUnit.SECONDS))
                }
            }
        }
        CodexSession({ child }, {}, { if (it == "Codex 正在执行任务") ready.complete(Unit) }).use { session ->
            val task = async { runCatching { session.runTask("执行", null) {} } }
            try {
                withTimeout(3000) { ready.await() }
                val stop = launch { session.cancel() }
                withTimeout(3000) { writing.await() }
                withTimeout(2000) { stop.cancelAndJoin() }
                assertTrue(session.isClosed)
                assertTrue(task.await().isFailure)
            } finally { release.countDown() }
        }
    }

    @Test fun closingWhileBrowserIsOpenReleasesLoginWaiter() = runBlocking {
        val child = ScriptedProcess(account = "null")
        val opened = CompletableDeferred<Unit>()
        child.handle = { method, req ->
            if (method == "account/login/start")
                child.reply(req, """{"type":"chatgpt","loginId":"id","authUrl":"https://auth.openai.com/example"}""")
        }
        CodexSession({ child }, {}, {}).use { session ->
            val waiting = async { runCatching { session.login { opened.complete(Unit) } } }
            withTimeout(5_000) {
                opened.await()
                session.close()
                assertTrue(waiting.await().exceptionOrNull() is CancellationException)
            }
        }
    }

    @Test fun terminalErrorUsesStructuredErrorWithoutRawDiagnostics() = runBlocking {
        val child = ScriptedProcess()
        child.handle = { method, req ->
            if (method == "turn/start") {
                child.reply(req, ACCEPT)
                child.notify("error", """{"threadId":"thread","turnId":"t","willRetry":false,
                    "error":{"message":"sensitive diagnostics","codexErrorInfo":"unauthorized"}}""".replace("\n", ""))
                child.done("failed")
            }
        }
        CodexSession({ child }, {}, {}).use { session ->
            assertEquals("Codex 登录已失效，请重新登录", runCatching { session.runTask("hi", null) {} }.exceptionOrNull()?.message)
        }
    }

    @Test fun turnFailureClassifiesOfficialHttpStatusAndKeepsProviderTextPrivate() = runBlocking {
        for ((info, expected) in listOf(
            """{"httpConnectionFailed":{"httpStatusCode":403}}""" to "Codex 服务拒绝了当前账号的访问请求（HTTP 403）",
            """{"responseStreamConnectionFailed":{"httpStatusCode":404}}""" to "请求的 Codex 服务或模型不可用（HTTP 404）",
            "\"usageLimitExceeded\"" to "本次 Codex 用量额度已耗尽",
            "\"badRequest\"" to "Codex 服务未接受当前模型的请求参数（推理强度 low）",
            """{"unknown":"SECRET"}""" to "Codex 未成功完成此轮任务",
        )) {
            val child = ScriptedProcess()
            child.handle = { method, req ->
                if (method == "turn/start") {
                    child.reply(req, ACCEPT)
                    val error = """{"message":"SECRET","codexErrorInfo":$info}"""
                    child.notify("turn/completed", """{"threadId":"thread","turn":{"id":"t","status":"failed","error":$error}}""")
                }
            }
            CodexSession({ child }, {}, {}).use { session ->
                assertEquals(expected, runCatching { session.runTask("test", null, effort = "low") {} }.exceptionOrNull()?.message)
            }
        }
    }

    @Test fun disposableHandshakeAcceptsAbsentOrNullAccountAndRejectsAccountData() = runBlocking {
        for (result in listOf("""{"requiresOpenaiAuth":true}""", """{"requiresOpenaiAuth":false}""", """{"account":null}""")) {
            checkAppServerHandshake(ScriptedProcess(accountResult = result))
        }
        for (result in listOf("{}", """{"unrelated":true}""", """{"requiresOpenaiAuth":"true"}""",
            """{"account":{},"requiresOpenaiAuth":true}""")) {
            val error = runCatching { checkAppServerHandshake(ScriptedProcess(accountResult = result)) }.exceptionOrNull()
            assertEquals("Codex 临时环境的账号状态检查失败。", error?.message)
        }
    }

    private class ScriptedProcess(
        var account: String = PLUS,
        val resumeError: Pair<Long, String>? = null,
        val stderr: String = "",
        val exit: Int = 0,
        val accountResult: String? = null,
        val onDestroy: () -> Unit = {},
    ) : Process() {
        private val stdout = PipedInputStream(65536)
        private val sender = PipedOutputStream(stdout)
        private val requests = CopyOnWriteArrayList<JsonObject>()
        val methods get() = requests.map { it.getValue("method").jsonPrimitive.content }
        var handle: (String, JsonObject) -> Unit = { _, _ -> }
        var accountOnRead: () -> String = { account }
        private val stdin = object : ByteArrayOutputStream() {
            override fun flush() {
                val request = Json.parseToJsonElement(toString(Charsets.UTF_8.name())).jsonObject
                reset()
                val method = request.getValue("method").jsonPrimitive.content
                requests.add(request)
                when (method) {
                    "initialize" -> reply(request, """{"userAgent":"test"}""")
                    "account/read" -> reply(request, accountResult ?: """{"account":${accountOnRead()}}""")
                    "thread/start", "thread/resume" -> {
                        if (method == "thread/resume" && resumeError != null) {
                            val (code, message) = resumeError
                            send("""{"id":${request["id"]},"error":{"code":$code,"message":"$message"}}""")
                        } else reply(request, """{"thread":{"id":"thread"}}""")
                    }
                    else -> handle(method, request)
                }
            }
        }

        fun params(method: String) = requests.single { it["method"]?.jsonPrimitive?.content == method }
            .getValue("params").jsonObject
        fun reply(req: JsonObject, result: String) = send("""{"id":${req["id"]},"result":$result}""")
        fun notify(method: String, params: String) = send("""{"method":"$method","params":$params}""")
        fun delta(text: String, turn: String) = notify("item/agentMessage/delta",
            """{"threadId":"thread","turnId":"$turn","itemId":"m","delta":"$text"}""")
        fun done(status: String, turn: String = "t", items: String = "[]") = notify("turn/completed",
            """{"threadId":"thread","turn":{"id":"$turn","status":"$status","items":$items}}""")
        fun item(item: String) = notify("item/completed", """{"threadId":"thread","turnId":"t","item":$item}""")
        fun send(line: String) {
            sender.write((line + "\n").toByteArray())
            sender.flush()
        }
        fun disconnect() = sender.close()
        override fun getOutputStream() = stdin
        override fun getInputStream() = stdout
        override fun getErrorStream() = ByteArrayInputStream(stderr.toByteArray())
        override fun waitFor() = exit
        override fun exitValue() = exit
        override fun destroy() { onDestroy(); disconnect() }
    }

    private companion object {
        const val PLUS = """{"type":"chatgpt","planType":"plus"}"""
        const val ACCEPT = """{"turn":{"id":"t","status":"inProgress"}}"""
        const val OLD_THREAD = "00000000-0000-7000-8000-000000000002"
    }
}
