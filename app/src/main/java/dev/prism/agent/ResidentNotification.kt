package dev.prism.agent

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.net.Uri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val TASK_INPUT = "prism_task_text"
internal const val CHANNEL = "prism_task"
internal const val COMPOSE_TASK = "dev.prism.COMPOSE_TASK"
internal const val VIEW_HANDOFF = "dev.prism.VIEW_HANDOFF"
internal const val OPEN_TASK_WINDOW = "dev.prism.OPEN_TASK_WINDOW"
internal const val EXTRA_ATTEMPT = "prism_attempt"
internal const val EXTRA_TASK_ID = "prism_task_id"
internal const val EXTRA_OPERATION = "prism_operation"

internal fun serviceNotification(context: Context, resident: Boolean, busy: Boolean, ready: Boolean, retrying: Boolean,
                                 task: TaskRecord?, taskWork: Boolean, operationId: String? = null): Notification {
    val fixed = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val handoff = task?.takeIf { it.phase.canReply && (!busy || taskWork && it.phase != TaskPhase.PAUSED) }
    val idle = handoff == null && resident && !busy && ready
    val openIntent = if (handoff != null) Intent(context, TaskReplyActivity::class.java)
        .setData(Uri.Builder().scheme("prism").authority("handoff").appendPath(handoff.id).appendPath(handoff.attempt.toString()).build())
        .putExtra(EXTRA_TASK_ID, handoff.id).putExtra(EXTRA_ATTEMPT, handoff.attempt)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    else Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    if (idle) openIntent.action = COMPOSE_TASK
    val open = PendingIntent.getActivity(context, 1, openIntent, fixed)
    fun command(action: String) = Intent(context, PrismService::class.java).setAction(action)
    val builder = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_prism)
        .setContentIntent(open).setOngoing(resident || busy).setOnlyAlertOnce(true).setShowWhen(false)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setContentTitle(handoff?.let { "Prism · ${it.phase.label}" } ?: if (busy) "Prism 任务进度" else "Prism 后台驻留")
        .setContentText(when {
            handoff != null -> handoff.note.ifBlank { "可回复并继续这项任务" }
            taskWork && task != null && task.progressAt > 0 -> task.lastStep + " · 距上次进展"
            busy -> "点此查看进度"
            ready -> "已就绪，点此输入新任务"
            retrying -> "运行环境暂未就绪，正在等待重连"
            else -> "正在启动本机 Linux"
        })
    if (taskWork && handoff == null && task != null && task.progressAt > 0) {
        val clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(task.progressAt))
        builder.setWhen(task.progressAt).setShowWhen(true).setUsesChronometer(true)
            .setStyle(Notification.BigTextStyle().bigText("上次进展 $clock · ${task.lastStep}\n长时间无变化可点通知查看进度或开启任务小窗。"))
    }
    if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
    if (idle || handoff != null) {
        builder.setStyle(Notification.BigTextStyle().bigText(handoff?.note ?: "点通知可输入新任务，也可使用下方的快捷输入。"))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val intent = if (handoff == null) command(PrismService.NOTIF_TASK) else command(PrismService.NOTIF_RESUME).apply {
            data = Uri.Builder().scheme("prism").authority("reply").appendPath(handoff.id).appendPath(handoff.attempt.toString()).build()
            putExtra(EXTRA_TASK_ID, handoff.id); putExtra(EXTRA_ATTEMPT, handoff.attempt)
        }
        val reply = PendingIntent.getForegroundService(context, 3, intent, flags)
        val label = if (handoff == null) "输入任务" else "回复原任务"
        val action = Notification.Action.Builder(Icon.createWithResource(context, android.R.drawable.ic_menu_edit), label, reply)
            .addRemoteInput(RemoteInput.Builder(TASK_INPUT).setLabel(label).build())
            .setAllowGeneratedReplies(false)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
        if (Build.VERSION.SDK_INT >= 31) action.setAuthenticationRequired(true)
        builder.addAction(action.build())
        if (handoff?.phase == TaskPhase.ACTION) {
            val acknowledge = Intent(intent).setAction(PrismService.NOTIF_ACTION_DONE)
            val next = PendingIntent.getForegroundService(context, 5, acknowledge, fixed)
            val resume = Notification.Action.Builder(null, "已处理，继续", next)
            if (Build.VERSION.SDK_INT >= 31) resume.setAuthenticationRequired(true)
            builder.addAction(resume.build())
        }
    }
    if (taskWork && handoff == null && task != null) {
        val window = Intent(context, MainActivity::class.java).setAction(OPEN_TASK_WINDOW)
            .setData(Uri.Builder().scheme("prism").authority("window").appendPath(task.id).appendPath(task.attempt.toString()).build())
            .putExtra(EXTRA_TASK_ID, task.id).putExtra(EXTRA_ATTEMPT, task.attempt)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        builder.addAction(Notification.Action.Builder(null, "任务小窗", PendingIntent.getActivity(context, 6, window, fixed)).build())
    }
    if (handoff == null && (busy || resident)) {
        val action = if (busy) PrismService.STOP else PrismService.DISABLE
        val stopIntent = command(action)
        if (busy && operationId != null) {
            stopIntent.data = Uri.Builder().scheme("prism").authority("stop").appendPath(operationId).build()
            stopIntent.putExtra(EXTRA_OPERATION, operationId)
        }
        if (taskWork && task != null) {
            stopIntent.data = Uri.Builder().scheme("prism").authority("stop").appendPath(task.id).appendPath(task.attempt.toString()).build()
            stopIntent.putExtra(EXTRA_TASK_ID,task.id).putExtra(EXTRA_ATTEMPT,task.attempt)
        }
        val pending = PendingIntent.getService(context, if (busy) 2 else 4, stopIntent, fixed)
        builder.addAction(Notification.Action.Builder(Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
            if (busy) "停止任务" else "退出驻留", pending).build())
    }
    return builder.build()
}
