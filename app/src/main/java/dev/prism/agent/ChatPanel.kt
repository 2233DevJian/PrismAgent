package dev.prism.agent

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.*

internal class ChatPanel(private val ui: ChatDesign, title: String, private val drawer: Boolean) {
    private val dialog = Dialog(ui.context)
    private val shell = ui.stack()
    private val content = ui.stack()
    init {
        with(ui) {
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            shell.background = shape(paper, if (drawer) 0 else 22)
            shell.setPadding(dp(13), dp(11), dp(13), dp(14))
            val bar = row()
            bar.addView(if (drawer) wordmark(30) else text(title, 21, ink, true), params(0, -2, 1f))
            bar.addView(iconButton(R.drawable.ic_close, "关闭") { dialog.dismiss() }, params(44, 44))
            pad(bar, 8, 3)
            shell.addView(bar)
            val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; addView(content) }
            shell.addView(scroll, params(-1, if (drawer) 0 else -2, if (drawer) 1f else 0f))
            dialog.setContentView(shell)
            dialog.setCanceledOnTouchOutside(true)
        }
    }
    fun section(title: String) = with(ui) {
        content.addView(text(title, 12, muted, true).apply { setPadding(dp(12), dp(18), 0, dp(4)) })
    }
    fun entry(res: Int, title: String, detail: String = "", enabled: Boolean = true, run: () -> Unit) {
        val item = ui.actionRow(res, title, detail) { dialog.dismiss(); run() }
        item.isEnabled = enabled
        if (!enabled) item.alpha = .47f
        content.addView(item)
    }
    fun note(value: String): TextView = with(ui) {
        text(value, 13, muted).also { pad(it, 12, 7); content.addView(it) }
    }
    fun onDismiss(run: () -> Unit) { dialog.setOnDismissListener { run() } }
    fun show() = with(ui) {
        val w = requireNotNull(dialog.window)
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.setGravity(if (drawer) Gravity.START else Gravity.BOTTOM)
        val metrics = (context as android.app.Activity).windowManager.currentWindowMetrics
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val width = metrics.bounds.width() - bars.left - bars.right
        val avail = (metrics.bounds.height() - bars.top - bars.bottom).coerceAtLeast(dp(120))
        val panelWidth = if (drawer) minOf(dp(328), (width * .87f).toInt()) else minOf(dp(550), width)
        shell.measure(android.view.View.MeasureSpec.makeMeasureSpec(panelWidth, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(avail, android.view.View.MeasureSpec.AT_MOST))
        w.setLayout(panelWidth, if (drawer) ViewGroup.LayoutParams.MATCH_PARENT else minOf(shell.measuredHeight, avail))
        w.setDimAmount(.26f)
        dialog.show()
    }
}
