package dev.prism.agent

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ServiceAndHistoryTest {
    @Test fun stopTargetsTheDisplayedOperationAndOnlyItsActiveTaskAttempt() {
        val task = TaskRecord("a", "prompt", attempt = 2)
        val current = ScreenState(busy = true, operationId = "current", activeTaskId = task.id, task = task)
        assertTrue(current.acceptsStop("current", task.id, 2))
        assertTrue(current.acceptsStop(null, task.id, 2)) // Existing picture-in-picture action.
        assertFalse(current.acceptsStop("previous", task.id, 2))
        assertFalse(current.acceptsStop("current", task.id, 1))
        assertFalse(current.acceptsStop(null, null, null))
        val starting = current.copy(activeTaskId = null, operationId = "next")
        assertFalse(starting.acceptsStop(null, task.id, 2))
        assertFalse(starting.acceptsStop("current", null, null))
        assertTrue(starting.acceptsStop("next", null, null))
        assertFalse(starting.copy(busy = false).acceptsStop("next", null, null))
    }

    @Test fun notificationContinuationRestoresOnlyItsOwnUnsentFollowUp() {
        assertEquals("未发送的补充", followUpDraft("a", "a", "未发送的补充"))
        assertEquals("", followUpDraft("a", "b", "未发送的补充"))
        assertEquals("", followUpDraft(null, "b", "未发送的补充"))
    }
    @Test fun coldForegroundStartsPublishBeforeAnyDispatchIncludingEarlyReturns() {
        for (action in listOf(PrismService.RESTORE_REPLY, PrismService.NOTIF_RESUME, PrismService.NOTIF_ACTION_DONE,
                PrismService.NOTIF_TASK, PrismService.ENABLE, PrismService.PREPARE, PrismService.LOGIN,
                PrismService.RUN, PrismService.RESUME)) {
            val events = mutableListOf<String>()
            val result = dispatchServiceStart(action, false, { events += "foreground" }) { events += "handle"; 7 }
            assertEquals(action, listOf("foreground", "handle"), events)
            assertEquals(7, result)
        }
    }

    @Test fun ordinaryStopCloseDisableAndStickyRestartsRetainTheirOwnLifecycle() {
        for (action in listOf(PrismService.STOP, PrismService.CLOSE_TASK, PrismService.DISABLE, null)) {
            val result = dispatchServiceStart(action, false, { fail("unexpected foreground promotion for $action") }) { true }
            assertTrue(result)
        }
    }

    @Test fun stickyResidentRestoresForegroundBeforeDispatch() {
        val events = mutableListOf<String>()
        dispatchServiceStart(null, true, { events += "foreground" }) { events += "handle" }
        assertEquals(listOf("foreground", "handle"), events)
    }

    @Test fun changingGoogleConversationKeepsPerTurnAccountingBaseline() {
        fun usage(n: Int) = buildJsonObject { putJsonObject("total") { put("totalTokens", n); put("outputTokens", n) } }
        val first = TaskRecord("id", "prompt", thread = "old").withUsage(usage(1000)).continueWith("continue")
        val continued = first.withThread("new", threadScopedUsage = false)
        val report = addPriorApiUsage(first.usage, usage(500))
        val next = continued.withUsage(report).withUsage(report)
        assertEquals(1500L, next.tokenDays.values.sumOf { it.total })
        assertEquals(1000L, next.priorOutput)
        val codex = first.withThread("new", threadScopedUsage = true).withUsage(usage(500))
        assertEquals(1500L, codex.tokenDays.values.sumOf { it.total })
        assertEquals(0L, codex.priorOutput)
    }

    @Test fun signInPrecedesNewRecordAndAttachmentOwnership() {
        var activeId = "previous"
        val pending = mutableListOf("材料.txt")
        assertThrows(IllegalStateException::class.java) {
            newRun(false, "任务", false, "low").also { activeId = it.id; pending.clear() }
        }
        assertEquals("previous", activeId)
        assertEquals(listOf("材料.txt"), pending)
        assertEquals("low", newRun(true, "任务", false, "low").effort)
    }

    @Test fun rejectionAndLateReceiptsCannotClearAnotherSubmission() {
        val initial = PrismState.changes.value
        try {
            PrismState.update { it.copy(submission = SubmissionReceipt("new", SubmissionStatus.PENDING)) }
            PrismState.finishSubmission("old", false)
            assertEquals(SubmissionStatus.PENDING, PrismState.changes.value.submission?.status)
            PrismState.finishSubmission("new", true)
            PrismState.finishSubmission("new", false)
            assertEquals(SubmissionStatus.ACCEPTED, PrismState.changes.value.submission?.status)
            PrismState.update { it.copy(submission = SubmissionReceipt("next", SubmissionStatus.PENDING)) }
            PrismState.finishSubmission("next", false)
            assertEquals(SubmissionStatus.REJECTED, PrismState.changes.value.submission?.status)
        } finally { PrismState.update { initial } }
    }

    @Test fun streamingTailKeepsSurrogatePairsAtTheCut() {
        val pair = "🙂"
        assertEquals("a".repeat(47_999), (pair + "a".repeat(47_999)).replyTail())
        assertEquals(pair + "a".repeat(47_998), ("x" + pair + "a".repeat(47_998)).replyTail())
        assertEquals("a".repeat(48_000), "a".repeat(48_005).replyTail())
    }

    @Test fun repeatedFollowUpStartsAFreshTraceAndKeepsResumeContext() {
        val old = TaskRecord("id", "重新核对", reply = "已查看", usage = "{broken",
            lastToolStep = "已查看表格", toolTrace = listOf(ToolStep("read_task_file", "已查看表格", 1)))
        val next = old.continueWith(old.prompt)
        assertEquals(old.prompt, next.followUp)
        assertTrue(next.toolTrace.isEmpty())
        assertTrue(old.lastToolStep in next.continuationPrompt())
        assertEquals(0L, next.priorOutput)
    }

    @Test fun boundedTurnsKeepEachQuestionPairedWithItsAnswer() {
        var task = TaskRecord("id", "首问", reply = "首答")
        for (n in 1..70) task = task.continueWith("问$n").copy(reply = "答$n")
        assertEquals((38..69).map { "问$it" to "答$it" }, task.previousTurns.map { it.input to it.output })
        assertEquals(task.previousTurns.map { it.input }, task.earlierReplies)
        assertEquals("问70", task.followUp)
    }

    @Test fun legacyTurnsMigrateOnceWithoutReinsertingOldEmptyAnswers() {
        val earlier = JsonArray((1..60).map { JsonPrimitive("问$it") })
        val known = (29..60).map { ChatTurn("问$it", "答$it") }
        val row = buildJsonObject {
            put("id", "id"); put("prompt", "首问"); put("earlierReplies", earlier.toString())
            put("previousTurns", JsonArray(known.map { JsonArray(listOf(JsonPrimitive(it.input), JsonPrimitive(it.output))) }).toString())
        }
        assertEquals(known, PrismState.restoredTask(row)?.previousTurns)
        val onlyInputs = JsonObject(row - "previousTurns")
        assertEquals(known.map { it.input }, PrismState.restoredTask(onlyInputs)?.earlierReplies)
    }

    @Test fun corruptRowsAreIsolatedAndOptionalFieldsRecover() {
        for (raw in listOf(null, 3, "[]", "{", """{"id":"other","prompt":"合法标题"}""",
                """{"id":null,"prompt":"x"}""", """{"id":"id","prompt":{}}"""))
            assertNull(PrismState.historyTask("id", raw))
        val raw = """{"id":"id","prompt":"完整记录","attempt":{},"usage":"{broken",
            "earlierReplies":"{broken","previousTurns":[4,["a"],["问","答"]],
            "toolTrace":[null,{"tool":"x","desc":"一步"}],"phase":[],"effort":false}"""
        val recovered = requireNotNull(PrismState.historyTask("id", raw))
        assertEquals(listOf(ChatTurn("问", "答")), recovered.previousTurns)
        assertEquals(listOf(ToolStep("x", "一步", 0)), recovered.toolTrace)
        assertEquals(TaskPhase.PAUSED, recovered.phase)
        assertEquals("medium", recovered.effort)
        assertTrue(recovered.usage.isEmpty())
    }

    @Test fun malformedUsageFieldsAreIsolatedFromValidCounters() {
        val raw = """{"total":{"inputTokens":"bad","outputTokens":18,"totalTokens":[]},
            "last":4,"modelContextWindow":-2}"""
        assertEquals("""{"total":{"outputTokens":18}}""", raw.usageCounters().toString())
        assertNull("""{"total":[],"modelContextWindow":"unknown"}""".usageCounters())
    }

    @Test fun nativeThemeFollowsUserChoiceAndSystemFallback() {
        assertTrue(isPrismDark("dark", false))
        assertFalse(isPrismDark("light", true))
        assertTrue(isPrismDark("system", true))
        assertFalse(isPrismDark("system", false))
    }
}
