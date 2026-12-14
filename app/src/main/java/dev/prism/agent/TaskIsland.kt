package dev.prism.agent

import android.app.Activity
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as Params
import android.widget.Toast
import kotlinx.coroutines.delay

internal data class IslandTurn(val id: String, val attempt: Int)
internal data class IslandCard(val turn: IslandTurn?, val phase: TaskPhase?, val label: String, val detail: String)
private val standby = IslandCard(null, null, "Prism 正在等待任务…", "")
private val TaskPhase.needsUser get() = this == TaskPhase.ACTION || this == TaskPhase.INPUT || this == TaskPhase.REVIEW

/** Leaving the editor can restore a pending handoff. Browsing history or starting
 * the service alone must never bring up an old turn or animate a stopped task. */
internal fun ScreenState.islandCard(previous: IslandTurn?, background: Boolean = false): IslandCard? {
    val idle = if (background) standby else null
    val t = task ?: return idle
    val key = IslandTurn(t.id, t.attempt)
    val active = busy && activeTaskId == key.id
    val detail = when {
        active && t.phase == TaskPhase.RUNNING -> t.lastStep.ifBlank { "正在准备任务" }
        t.phase.needsUser && (active || key == previous || background && activeTaskId == null) ->
            t.note.ifBlank { "回到对话继续这项任务" }
        else -> return idle
    }
    return IslandCard(key, t.phase, t.phase.label, detail.take(320))
}

/** Main-thread only. The running window belongs to the service, never the editor's
 * Activity token. A permission-free preview uses an attached panel instead. */
internal object TaskIsland : ComponentCallbacks {
    private var surface: TaskIslandView? = null
    private var manager: WindowManager? = null
    private var geometry: TaskIslandGeometry? = null
    private var card: IslandCard? = null
    private var dismissed: IslandTurn? = null
    private var background = false
    private var idleHidden = false
    private var inPip = false
    private var hides = 0
    private fun options(c: Context) = c.getSharedPreferences("prism_service", Context.MODE_PRIVATE)
    private fun enabled(c: Context) = options(c).getBoolean("task_island", true) && Settings.canDrawOverlays(c)
    fun automatic(c: Context) = options(c).getInt("launch_mode", 0) != 2 && enabled(c)

    fun editor(activity: Activity, visible: Boolean, pinned: Boolean = false, leaving: Boolean = false) {
        inPip = pinned
        if (!background && leaving) {
            idleHidden = false
            dismissed = null
        }
        background = !visible && leaving && !pinned
        // A preview must never masquerade as real work after swiping home.
        if (card?.turn == null || visible && card?.phase != TaskPhase.RUNNING) remove()
        refresh(activity.applicationContext, PrismState.changes.value, true)
    }

    fun refresh(context: Context, state: ScreenState, recheck: Boolean = false) {
        if (inPip) { remove(); return }
        val next = state.islandCard(card?.turn, background)
        if (next == null) {
            if (card?.turn != null || card == standby || state.busy) remove()
            return
        }
        if (!recheck && next == card) return
        val hidden = if (next.turn == null) idleHidden else next.turn == dismissed
        val silent = options(context).getInt("launch_mode", 0) == 2 && (next.turn == null || card?.turn != next.turn)
        if (hidden || silent || !enabled(context)) {
            remove()
            return
        }
        idleHidden = false
        show(context.applicationContext, next)
    }

    fun open(activity: Activity): Boolean {
        if (!enabled(activity)) return false
        val next = PrismState.changes.value.islandCard(card?.turn, true) ?: return false
        dismissed = null
        idleHidden = false
        return show(activity.applicationContext, next)
    }

    fun preview(activity: Activity) {
        if (PrismState.changes.value.busy) return
        remove()
        val demo = IslandCard(null, TaskPhase.RUNNING, "整理附件", "已整理 3 个附件，正在核对文件名。")
        if (!show(if (Settings.canDrawOverlays(activity)) activity.applicationContext else activity, demo))
            Toast.makeText(activity, "暂时无法显示任务岛", Toast.LENGTH_SHORT).show()
    }

    fun serviceStopped(context: Context) {
        refresh(context, PrismState.changes.value, true)
    }

    private fun hide() {
        card?.turn?.let { dismissed = it }
        idleHidden = true
        remove()
    }

    private fun remove() {
        surface?.let { view ->
            view.context.unregisterComponentCallbacks(this)
            runCatching { manager?.removeViewImmediate(view) }
        }
        manager = null
        surface = null
        geometry = null
        card = null
    }

    private fun show(context: Context, next: IslandCard): Boolean {
        if (card == next && surface != null) return true
        // New turns get a new view, so a tap begun on the old Stop button cannot
        // accidentally cancel a newer task.
        if (card?.turn != next.turn) remove()
        return try {
            val view = surface ?: attach(context, next.turn)
            val running = next.phase == TaskPhase.RUNNING
            if (!running && next.phase != card?.phase) view.collapse()
            view.bind(next.label, next.detail, running, next.phase?.needsUser == true, running)
            card = next
            true
        } catch (_: RuntimeException) {
            remove()
            false
        }
    }

    private fun attach(c: Context, key: IslandTurn?): TaskIslandView {
        val app = c.applicationContext
        val type = if (c is Activity) Params.TYPE_APPLICATION_PANEL else Params.TYPE_APPLICATION_OVERLAY
        val host = if (c is Activity) c else {
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            app.createDisplayContext(display).createWindowContext(type, null)
        }
        val wm = host.getSystemService(WindowManager::class.java)
        val view = TaskIslandView(host, { openEditor(app, key) }, { stop(app, key) }, ::hide)
        val flags = Params.FLAG_NOT_FOCUSABLE or Params.FLAG_NOT_TOUCH_MODAL or Params.FLAG_WATCH_OUTSIDE_TOUCH or
            Params.FLAG_LAYOUT_IN_SCREEN or Params.FLAG_LAYOUT_NO_LIMITS or Params.FLAG_HARDWARE_ACCELERATED
        val p = Params(Params.WRAP_CONTENT, Params.WRAP_CONTENT, type, flags, PixelFormat.TRANSLUCENT)
        if (c is Activity) p.token = c.window.decorView.windowToken
        p.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        // A centered wrap-content window changes its left edge when the tray opens.
        // Do not animate that edge separately: it would carry the camera pill sideways.
        if (Build.VERSION.SDK_INT >= 34) p.setCanPlayMoveAnimation(false)
        p.setTitle("Prism Task Island")
        p.setFitInsetsTypes(0)
        p.layoutInDisplayCutoutMode = Params.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        place(wm, view, p)
        if (hides > 0) view.visibility = View.INVISIBLE
        wm.addView(view, p)
        surface = view
        manager = wm
        host.registerComponentCallbacks(this)
        return view
    }

    private fun place(wm: WindowManager, view: TaskIslandView, p: Params) {
        val m = wm.maximumWindowMetrics
        val bars = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
        val cuts = m.windowInsets.displayCutout?.boundingRects.orEmpty()
            .map { IslandRect(it.left, it.top, it.right, it.bottom) }
        val g = TaskIslandGeometry.calculate(m.bounds.width(), m.bounds.height(), cuts, bars.top,
            view.resources.displayMetrics.density)
        geometry = g
        p.x = g.centerX - m.bounds.width() / 2
        p.y = g.top
        view.geometry(g.width, g.height, g.gap)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val view = surface ?: return
        val wm = manager ?: return
        view.post {
            if (surface !== view) return@post
            val p = view.layoutParams as Params
            try { place(wm, view, p); wm.updateViewLayout(view, p) }
            catch (_: RuntimeException) { remove() }
        }
    }
    override fun onLowMemory() = Unit

    private fun openEditor(app: Context, key: IslandTurn?) {
        if (key != card?.turn) return
        val intent = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (key != null) intent.setAction(VIEW_HANDOFF).putExtra(EXTRA_TASK_ID, key.id).putExtra(EXTRA_ATTEMPT, key.attempt)
        try {
            app.startActivity(intent)
            if (key == null || card?.phase != TaskPhase.RUNNING) hide() else surface?.collapse()
        } catch (_: RuntimeException) { Toast.makeText(app, "请从通知栏返回 Prism", Toast.LENGTH_SHORT).show() }
    }

    private fun stop(app: Context, key: IslandTurn?) {
        if (key != card?.turn) return
        if (key == null) { remove(); return } // preview never touches PrismService
        val state = PrismState.changes.value
        if (state.task?.phase != TaskPhase.RUNNING || !state.acceptsStop(null, key.id, key.attempt)) return
        try {
            app.startService(Intent(app, PrismService::class.java).setAction(PrismService.STOP)
                .putExtra(EXTRA_TASK_ID, key.id).putExtra(EXTRA_ATTEMPT, key.attempt))
            surface?.collapse()
        } catch (_: RuntimeException) { Toast.makeText(app, "请从通知栏停止任务", Toast.LENGTH_SHORT).show() }
    }

    suspend fun <T> withHidden(keepCompact: (Rect) -> Boolean, block: suspend () -> T): T {
        val view = surface
        val g = geometry
        if (view != null && g != null && view.width == g.width && view.height == g.height && hides == 0) {
            val at = IntArray(2)
            view.getLocationOnScreen(at)
            if (keepCompact(Rect(at[0], at[1], at[0] + view.width, at[1] + view.height))) return block()
        }
        hides++
        try {
            if (view != null) {
                view.visibility = View.INVISIBLE
                delay(80) // allow WindowManager and accessibility to publish updated regions
            }
            return block()
        } finally {
            if (--hides == 0) surface?.visibility = View.VISIBLE
        }
    }
}
