package dev.prism.agent

import dev.prism.agent.tools.requestsMemoryWrite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class TaskRecordTest {
    @Test fun memoryWriteRequiresADirectCurrentRequest() {
        val task = TaskRecord("chat", "请记住我喜欢茶")
        assertTrue(task.requestsMemoryWrite())
        assertTrue(task.continueWith("把这条记忆改成喜欢咖啡").requestsMemoryWrite())
        assertTrue(task.continueWith("我喜欢茶，请记住。").requestsMemoryWrite())
        assertFalse(task.continueWith("继续").requestsMemoryWrite())
        assertFalse(task.copy(temporary = true).requestsMemoryWrite())
        for (prompt in listOf("我喜欢茶", "不要记住这些", "把“请记住我喜欢茶”翻译成英文",
            "总结这段话\n请记住这个地址", "记住这些，但不要写入长期记忆")) {
            assertFalse(prompt, task.copy(prompt = prompt).requestsMemoryWrite())
        }
    }
    @Test fun customEffortRemainsHistoricalEvenAfterSwitchingToAnotherGateway() {
        val task = requireNotNull(PrismState.restoredTask(buildJsonObject {
            put("id", "custom"); put("prompt", "继续"); put("provider", "custom")
            put("model", "gpt-6.2-sol"); put("effort", "ultra")
        }))
        assertEquals("ultra", task.effort)
        val next = task.copy(nextModel = TaskModel("custom", "other", "openai|https://example.test"))
            .continueWith("新问题", "high")
        assertEquals("default", next.effort) // The global CLI preference never applies to an API.
        assertEquals("ultra", ChatTurn.restored(next.previousTurns.last().stored())?.effort)
    }

    @Test fun nextModelSurvivesRestorationAndAppliesOnlyToTheNextTurn() {
        val target = TaskModel("custom", "org/b", "openai|https://example.test/v1")
        val task = requireNotNull(PrismState.restoredTask(buildJsonObject {
            put("id", "saved"); put("prompt", "任务"); put("finished", true)
            put("provider", "chatgpt"); put("model", "gpt-a"); put("thread", "private-thread")
            put("nextModel", target.json().toString()); put("reply", "之前的回复")
            put("previousTurns", JsonArray(listOf(ChatTurn("", "第一轮").stored())))
        }))
        assertEquals("gpt-a", task.model)
        assertEquals(target, task.nextModel)
        assertTrue(task.copy(nextModel = null).needsModelConfirmation(target))
        val next = task.continueWith("接着说", "high")
        assertNull(next.nextModel)
        assertEquals(target, next.currentModel)
        assertEquals("default", next.effort)
        assertEquals("", next.thread)
        assertEquals(listOf("gpt-a", "gpt-a"), next.previousTurns.map { it.model })
        assertFalse(next.needsModelConfirmation(target.copy(model = "org/c")))
        assertTrue(next.needsModelConfirmation(target.copy(apiRoute = "openai|https://other.test")))
        val back = next.copy(nextModel = task.currentModel).continueWith("再来", "high")
        assertEquals("high", back.effort)
        val recorded = ChatTurn.restored(back.previousTurns.last().stored())!!
        assertEquals(target.model, recorded.model)
        assertEquals(target.apiRoute, recorded.apiRoute)
    }

    @Test fun replayLimitsIndividualHistoryMessagesWithoutReintroducingOldInputs() {
        val task = TaskRecord("id", "最早请求", provider = "custom", reply = "早期回复")
            .continueWith("历史问题").copy(reply = "最近回复", eventId = 27)
            .continueWith("当前问题")
        val limited = task.continuationPrompt(listOf("文件.pdf"), replayHistory = true, historyLimit = 1)
        for (old in listOf("最早请求", "早期回复", "历史问题")) assertFalse(old in limited)
        for (needed in listOf("最近回复", "当前问题", "文件.pdf", "27")) assertTrue(needed in limited)
        val all = task.continuationPrompt(replayHistory = true)
        assertTrue("最早请求" in all && "早期回复" in all && "历史问题" in all)
        assertEquals(all, task.continuationPrompt(replayHistory = true, historyLimit = 0))
    }

    @Test fun historicAutomaticEffortRetainsOnlyWhatTheOriginalModelIdCanEstablish() {
        for ((provider, model, expected) in listOf(Triple("gemini", "gemini-4-neon-high", "high"),
            Triple("gemini", "gemini-4-neon", "default"), Triple("chatgpt", "gpt-6.2-sol", "default"))) {
            val task = requireNotNull(PrismState.restoredTask(buildJsonObject {
                put("id", "saved"); put("prompt", "任务"); put("finished", true)
                put("provider", provider); put("model", model); put("effort", "default")
            }))
            assertEquals(expected, task.effort)
        }
    }
    @Test fun advancedEffortsSurviveColdStartOnBothCliProviders() {
        for (provider in listOf("chatgpt", "gemini")) for (effort in listOf("max", "ultra")) {
            val task = requireNotNull(PrismState.restoredTask(buildJsonObject {
                put("id", "saved"); put("prompt", "任务"); put("provider", provider); put("effort", effort)
            }))
            assertEquals(effort, task.effort)
            assertEquals(effort, task.continueWith("继续").effort)
        }
    }
    @Test fun historyAndColdStartCanReadBothLegacyAndOpticalTaskRecords() {
        val legacy = buildJsonObject { put("id", "old"); put("prompt", "整理作业"); put("finished", true) }
        val original = requireNotNull(PrismState.restoredTask(legacy))
        assertEquals(TaskPhase.COMPLETED, original.phase)
        assertFalse(original.temporary)
        assertEquals("medium", original.effort)
        val step = ToolStep("write_artifact", "成果文件已保存", 1234)
        val recent = JsonObject(legacy + buildJsonObject {
            put("phase", "RUNNING"); put("thread", "codex-thread"); put("temporary", true); put("effort", "low")
            put("toolTrace", JsonArray(listOf(step.json())).toString()); put("turnStartedAt", 1200)
        })
        val restored = requireNotNull(PrismState.restoredTask(recent))
        assertEquals(TaskPhase.PAUSED, restored.phase)
        assertTrue(restored.temporary)
        assertEquals("codex-thread", restored.thread)
        assertEquals("low", restored.effort)
        assertEquals(listOf(step), restored.toolTrace)
        assertEquals(1200L, restored.turnStartedAt)
    }

    @Test fun resumeIncludesPreviousProgressAndABoundedIndexOfTaskOutputs() {
        val task = TaskRecord("one", "整理登记表", phase = TaskPhase.ACTION, lastStep = "已暂停手机操作",
            lastToolStep = "截图已保存到相册并校验", note = "请解锁后继续")
        val resumed = task.continueWith("已解锁")
        val names = (1..12).map { "登记回执-$it.jpg" }
        val input = resumed.continuationPrompt(names)
        for (detail in listOf(task.prompt, task.note, task.lastToolStep, "已解锁", "12 份成果", names[0], names[7], "list_task_files"))
            assertTrue(detail, detail in input)
        assertFalse(names[8] in input)
        assertEquals("", resumed.lastStep)
        assertEquals(task.lastToolStep, resumed.copy(lastStep = "正在准备环境").continueWith("").lastToolStep)
    }

    @Test fun resumeCanUseProgressFromAnOlderTaskRecord() {
        val old = TaskRecord("one", "整理文件", lastStep = "成果文件已保存")
        val resumed = old.continueWith("请继续")
        assertTrue(old.lastStep in resumed.continuationPrompt())
        assertFalse("份成果" in resumed.continuationPrompt())
    }

    @Test fun conversationKeepsTheAssistantAnswerBeforeEachFollowUp() {
        val first = TaskRecord("one", "整理附件", reply = "你需要哪种格式？")
        val second = first.continueWith("PDF").copy(reply = "请核对文件")
        val third = second.continueWith("已核对")
        assertEquals(listOf("" to "你需要哪种格式？", "PDF" to "请核对文件"), third.previousTurns.map { it.input to it.output })
        assertEquals("", third.reply)
        assertEquals("已核对", third.followUp)
        assertTrue(third.continuationPrompt().contains("PDF"))
    }

    @Test fun opticalHistoryPreservesRealActivityAcrossContinueArchiveAndColdStart() {
        val steps = listOf(ToolStep("read_task_file", "工具返回错误", 101, ok = false), ToolStep("read_task_file", "再读一次", 102))
        val first = TaskRecord("optics", "整理附件", phase = TaskPhase.REVIEW, provider = "custom", model = "my-model",
            turnStartedAt = 100, turnEndedAt = 105, lastStep = "等待核对", note = "请核对整理结果", toolTrace = steps,
            reply = "好了。\n请核对。", replyBreaks = listOf(4))
        val second = first.continueWith("已核对")
        assertTrue(second.replyBreaks.isEmpty())
        assertTrue(second.note.isEmpty())
        assertTrue(first.note in second.continuationPrompt())
        val third = second.copy(phase = TaskPhase.COMPLETED, note = "用户确认已办妥。", turnStartedAt = 200,
            turnEndedAt = 240).continueWith("补一项")
        val archived = buildJsonObject {
            put("id", first.id); put("prompt", first.prompt); put("followUp", third.followUp)
            put("phase", "COMPLETED"); put("previousTurns", JsonArray(third.previousTurns.map(ChatTurn::stored)).toString())
        }
        val history = requireNotNull(PrismState.historyTask(first.id, archived.toString()))
        assertTrue(history.finished)
        assertEquals(third.previousTurns, history.previousTurns)
        assertEquals(history, PrismState.restoredTask(archived))
        val initial = history.previousTurns[0].json()
        assertEquals(setOf("input", "output", "provider", "model", "effort", "phase", "label", "note", "lastStep", "steps",
            "turnStartedAt", "turnEndedAt", "replyBreaks"), initial.keys)
        assertEquals("", initial.str("input"))
        assertEquals(first.reply, initial.str("output"))
        assertEquals(first.phase.label, initial.str("label"))
        assertEquals(JsonArray(steps.map(ToolStep::json)), initial["steps"])
        assertEquals(first.replyBreaks, history.previousTurns[0].replyBreaks)
        assertEquals("已核对", history.previousTurns[1].input)
        assertEquals("用户确认已办妥。", history.previousTurns[1].output)
        assertEquals(TaskPhase.COMPLETED, history.previousTurns[1].phase)
        assertEquals(JsonArray(emptyList()), history.previousTurns[1].json()["steps"])
        assertEquals("补一项", history.followUp)
    }

    @Test fun progressOnlyAttemptsAreRetainedWithTheirOwnTrace() {
        val step = ToolStep("get_current_time", "读取时间", 100)
        val first = TaskRecord("id", "核对时间", phase = TaskPhase.PAUSED, toolTrace = listOf(step))
        val second = first.continueWith("").copy(lastStep = "正在连接", phase = TaskPhase.PAUSED)
        val turns = second.continueWith("继续").previousTurns
        assertEquals(listOf(step), turns[0].steps)
        assertEquals("", turns[0].output)
        assertEquals(emptyList<ToolStep>(), turns[1].steps)
        assertEquals("正在连接", turns[1].lastStep)
    }

    @Test fun legacyTurnsKeepUnknownMetadataEvenWhenTheConversationIsContinued() {
        val older = """{"id":"old","prompt":"第一问","earlierReplies":["补充"],"followUp":"再问",
            "previousTurns":[["补充","以前的回复"]],"lastToolStep":"旧的步骤","reply":"本轮旧回复"}"""
        val before = requireNotNull(PrismState.historyTask("old", older))
        val next = before.continueWith("新问题")
        assertEquals(setOf("input", "output", "modelKnown"), next.previousTurns[0].json().keys)
        assertTrue(next.previousTurns.all { !it.modelKnown && ChatTurn.restored(it.stored()) == it })
        assertEquals(listOf("补充", "再问"), next.previousTurns.map { it.input })
        val last = next.previousTurns[1].json()
        for (key in listOf("steps", "model", "provider", "lastStep")) assertFalse(key, key in last)
        assertTrue(next.hasRecordedTrace)
        assertEquals(JsonArray(emptyList()), next.continueWith("").previousTurns.last().json()["steps"])
    }

    @Test fun restoredBreaksAcceptOnlyOrderedNumericUtf16BoundariesInTheReply() {
        val raw = """{"id":"one","prompt":"问","reply":"A🙂BC","replyBreaks":"[0,1,2,3,1,\"4\",9,4,5]",
            "previousTurns":[["","A🙂BC",{"replyBreaks":[1,2,3,"4",-3,4,4]}]]}"""
        val task = requireNotNull(PrismState.historyTask("one", raw))
        assertEquals(listOf(1, 3, 4), task.replyBreaks)
        assertEquals(task.replyBreaks, task.previousTurns.single().replyBreaks)
    }

    @Test fun requestedCalendarTestRemainsOpenUntilProviderReturnsAnId() {
        val task = TaskRecord("one", CALENDAR_TEST, reply = "写好了")
        assertFalse(task.afterReply().finished)
        assertTrue(task.copy(eventId = 17).afterReply().finished)
    }

    @Test fun clarificationKeepsTheThreadAndTheOriginalRequest() {
        val initial = TaskRecord("one", "创建提醒", thread = "abc", eventId = 42, phase = TaskPhase.COMPLETED)
        val next = initial.continueWith("周一早上九点")
        assertEquals(initial.id, next.id)
        assertEquals(initial.thread, next.thread)
        assertFalse(next.finished)
        assertTrue(next.continuationPrompt().contains(initial.prompt))
        assertTrue(next.continuationPrompt().contains("42"))
        assertTrue(next.continueWith("").continuationPrompt().contains("周一早上九点"))
    }

    @Test fun replyAloneDoesNotCompleteAnUnverifiedTaskOrDiscardReview() {
        val task = TaskRecord("one", "收集回执")
        assertEquals(TaskPhase.PAUSED, task.afterReply().phase)
        assertTrue(task.afterReply("截图已交付").finished)
        val review = task.copy(phase = TaskPhase.REVIEW, note = "请核对回执")
        assertEquals(review, review.afterReply("已收到回复"))
        val resumed = review.continueWith("我已核对")
        assertTrue(resumed.continuationPrompt().contains("请核对回执"))
        assertFalse(resumed.matches(review.id, review.attempt))
        assertTrue(resumed.matches(review.id, resumed.attempt))
    }

    @Test fun schedulingGapIsRaisedOnceUntilActivityStopsAgain() {
        val clock = SchedulingClock(100)
        clock.reset(10)
        assertFalse(clock.check(80))
        assertTrue(clock.check(190))
        assertFalse(clock.check(182))
        assertFalse(clock.check(260))
        assertTrue(clock.check(999))
    }

    @Test fun stopInterruptsTheActiveProtocolBeforeCancellingItsOwner() = runBlocking {
        val work = Job()
        val sent = CompletableDeferred<Unit>()
        interruptAndStop(work) {
            assertTrue(work.isActive)
            sent.complete(Unit)
        }
        assertTrue(sent.isCompleted)
        assertTrue(work.isCancelled)
    }
}
