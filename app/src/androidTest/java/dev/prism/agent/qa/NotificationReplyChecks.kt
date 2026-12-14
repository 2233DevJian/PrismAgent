package dev.prism.agent.qa

import android.app.Instrumentation
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.prism.agent.PrismState
import dev.prism.agent.TASK_INPUT
import dev.prism.agent.TaskPhase
import dev.prism.agent.serviceNotification
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val STAGED_PROMPT = "PRISM04-NOTIFY-QA This is a conversation-only test. Ask me what the sample code is and wait for my answer. Once I reply repeat the code and finish the task. Do not use device apps."
private const val STAGED_REPLY = "蓝石07。请只在对话回答并结束测试。"

internal fun verifyNotificationReply(instrumentation: Instrumentation): String {
    val context = instrumentation.targetContext
    val prefs = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE)
    check(prefs.getString("prompt", null) == STAGED_PROMPT &&
        prefs.getString("phase", null) == TaskPhase.INPUT.name &&
        !prefs.contains("queuedId") && !prefs.contains("queuedText")) {
        "The exact staged QA task must already be waiting for input with no queued reply"
    }
    check(!context.getSystemService(KeyguardManager::class.java).isDeviceLocked) { "Unlock the device first" }
    PrismState.load(context)
    val original = requireNotNull(PrismState.changes.value.task)
    check(original.prompt == STAGED_PROMPT && original.phase == TaskPhase.INPUT &&
        original.id.isNotBlank() && original.thread.isNotBlank() && original.attempt > 0)

    val notification = serviceNotification(context, resident = true, busy = false, ready = true,
        retrying = false, task = original, taskWork = false)
    val action = notification.actions.single { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }
    val inputs = requireNotNull(action.remoteInputs)
    check(inputs.single().resultKey == TASK_INPUT && action.actionIntent.creatorPackage == context.packageName)
    val fillIn = Intent()
    RemoteInput.addResultsToIntent(inputs, fillIn, Bundle().apply { putCharSequence(TASK_INPUT, STAGED_REPLY) })
    val deadline = SystemClock.elapsedRealtime() + 100_000L
    action.actionIntent.send(context, 0, fillIn)

    val nextAttempt = original.attempt + 1
    while (true) {
        val state = PrismState.changes.value
        val current = requireNotNull(state.task)
        check(current.id == original.id && current.thread == original.thread &&
            current.attempt in original.attempt..nextAttempt) { "Task identity, thread or attempt changed unexpectedly" }
        if (!state.busy && current.phase == TaskPhase.COMPLETED && current.attempt == nextAttempt) break
        check(SystemClock.elapsedRealtime() < deadline) {
            "Completion timed out at phase ${current.phase}, attempt ${current.attempt}"
        }
        Thread.sleep(200)
    }
    val completed = prefs.all
    check(completed["id"] == original.id && completed["thread"] == original.thread &&
        completed["attempt"] == nextAttempt && completed["phase"] == TaskPhase.COMPLETED.name &&
        completed["finished"] == true && completed["followUp"] == STAGED_REPLY &&
        "queuedId" !in completed && "queuedText" !in completed) { "Completed reply did not match the persisted task" }

    // Deliver the same generation again. Fence the Android send callback and give service dispatch
    // time on the target main looper before comparing the whole persisted task record.
    val sent = CountDownLatch(1)
    val main = Handler(Looper.getMainLooper())
    action.actionIntent.send(context, 0, fillIn, PendingIntent.OnFinished { _, _, _, _, _ -> sent.countDown() }, main)
    check(sent.await(5, TimeUnit.SECONDS)) { "Android did not acknowledge the stale PendingIntent send" }
    val settled = CountDownLatch(1)
    main.postDelayed({ settled.countDown() }, 2_000L)
    check(settled.await(5, TimeUnit.SECONDS)) { "Target main loop did not settle after stale delivery" }
    check(prefs.all == completed && PrismState.changes.value.task?.matches(original.id, nextAttempt) == true) {
        "Stale notification reply modified the completed task"
    }
    return "OK: Android RemoteInput, same task and thread, attempt ${original.attempt} -> $nextAttempt, durable COMPLETED, stale replay unchanged"
}
