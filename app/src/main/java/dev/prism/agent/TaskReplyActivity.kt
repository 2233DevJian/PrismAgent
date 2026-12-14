package dev.prism.agent

import android.app.Activity
import android.app.KeyguardManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast

/** A user-opened reply dialog for notification drawers that hide inline actions. */
class TaskReplyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PrismState.load(this)
        val task = pendingTask() ?: run { finish(); return }
        val dialog = OpticalDialog(this, "Prism · ${task.phase.label}")
        if (task.note.isNotBlank()) dialog.note(task.note)
        val input = dialog.field("任务回复", if (task.phase == TaskPhase.ACTION) "可补充说明" else "回复这项任务",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 32_000, lines = 4).apply {
            setText(savedInstanceState?.getString("draft"))
        }
        activeDialog = dialog
        dialog.action("查看任务") {
            startActivity(Intent(this, MainActivity::class.java).setAction(VIEW_HANDOFF)
                .putExtra(EXTRA_TASK_ID, task.id).putExtra(EXTRA_ATTEMPT, task.attempt)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
        }
        dialog.action(if (task.phase == TaskPhase.ACTION) "已处理，继续" else "回复原任务", primary = true) {
            val current = pendingTask()
            if (current == null) {
                Toast.makeText(this, "这条通知对应的任务已变化。", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                val answer = input.text.toString().trim()
                if (answer.isEmpty() && current.phase != TaskPhase.ACTION) {
                    input.error = "请输入给原任务的答复"
                    return@action
                }
                val send = Intent(this, PrismService::class.java)
                    .setAction(if (answer.isEmpty()) PrismService.NOTIF_ACTION_DONE else PrismService.NOTIF_RESUME)
                    .putExtra(EXTRA_TASK_ID, current.id).putExtra(EXTRA_ATTEMPT, current.attempt)
                if (answer.isNotEmpty()) RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(TASK_INPUT).build()),
                    send, Bundle().apply { putCharSequence(TASK_INPUT, answer) })
                try {
                    startForegroundService(send)
                    dialog.dismiss()
                    finish()
                } catch (_: RuntimeException) {
                    Toast.makeText(this, "系统未能启动续办服务，请从首页继续。", Toast.LENGTH_LONG).show()
                }
            }
        }
        editor = input
        dialog.show { if (!isFinishing && !isDestroyed && !isChangingConfigurations) finish() }
    }

    private var editor: EditText? = null
    private var activeDialog: OpticalDialog? = null
    override fun onDestroy() {
        activeDialog?.dismiss()
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("draft", editor?.text?.toString())
    }

    private fun pendingTask(): TaskRecord? {
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) return null
        return PrismState.changes.value.task?.takeIf { it.phase.canReply &&
            it.matches(intent.getStringExtra(EXTRA_TASK_ID), intent.getIntExtra(EXTRA_ATTEMPT, -1)) }
    }
}
