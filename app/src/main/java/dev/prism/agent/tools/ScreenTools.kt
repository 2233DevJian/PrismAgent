package dev.prism.agent.tools

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.prism.agent.TaskIsland
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

// Only retry accounting uses the page part. Input actions always require the exact live reference.
internal object ScreenReference {
    fun next(previousOnSamePage: String?, observation: Long): String {
        val page = previousOnSamePage?.substringBefore('~') ?: UUID.randomUUID().toString().take(12)
        return "$page~$observation"
    }

    private val issued = Regex("([0-9a-f]{8}-[0-9a-f]{3})~[0-9]+(\\.[0-9]+)?")
    fun retryTarget(reference: String): String {
        val parts = issued.matchEntire(reference) ?: return reference
        return parts.groupValues[1] + "~" + parts.groupValues[2]
    }
}

internal class ScreenTools(private val context: Context, private val checkWaitAllowed: () -> Unit) {
    private val pm = context.packageManager
    private val windowPolicy = ScreenWindowPolicy(context)
    private val calls = Mutex()
    private val screenshotPacer = ScreenshotPacer(SystemClock::elapsedRealtime) { delay(it) }
    private class Session {
        var snapshot: Snapshot? = null
        var lastObservation: Snapshot? = null
        var observationNumber = 0L
        var settleUntil = 0L
        fun afterInput() { settleUntil = SystemClock.elapsedRealtime() + 400L }
    }
    @Volatile private var session: Session? = null
    @Synchronized fun beginTask() { session = Session() }
    @Synchronized fun endTask() { session = null }
    @Synchronized fun invalidateObservations() { if (session != null) session = Session() }

    private data class Window(val service: ForegroundAppService, val id: Int, val pkg: String,
                              val epoch: Long, val bounds: Rect, val visible: Region, val root: AccessibilityNodeInfo)
    private data class Row(val node: AccessibilityNodeInfo, val fields: JsonObject, val tap: Int?)
    private data class Tree(val rows: List<Row>, val signature: String, val complete: Boolean,
                            val sensitive: Boolean, val truncated: Boolean)
    private data class Snapshot(val id: String, val service: ForegroundAppService, val window: Int, val pkg: String,
                                val epoch: Long, val bounds: Rect, val visible: Region, val signature: String,
                                val sampledAt: Long, val editorSession: Long?, val visual: IntArray? = null)

    private fun Session.ensureActive() {
        if (this !== session) throw ToolProblem("本次屏幕观察已失效，请在当前任务中重新读取目标窗口。")
    }

    fun call(name: String, args: JsonObject): JsonObject {
        val task = session ?: throw ToolProblem("请先启动 Prism 任务。")
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Screen tools require an MCP worker thread" }
        return runBlocking {
            try {
                withTimeout(38_000L) {
                    // Waiting for a user switching apps must not hold up other screen requests.
                    if (name == "wait_for_app") withContext(Dispatchers.Main.immediate) { waitForApp(task, args) }
                    else calls.withLock {
                        withContext(Dispatchers.Main.immediate) {
                            task.ensureActive()
                            when (name) {
                                "list_apps" -> listApps(args)
                                "open_app" -> openApp(task, args)
                                "navigate_home", "navigate_recents" -> navigateSystem(task, name, args)
                                else -> operate(task, name, args)
                            }
                        }
                    }
                }
            } catch (e: ScreenInTransition) { throw ToolProblem(e.message.orEmpty()) }
            catch (_: TimeoutCancellationException) { throw ToolProblem("屏幕服务响应超时，请重新读取当前状态以核对操作结果。") }
        }
    }

    private fun launcherIntent(pkg: String? = null) = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
    private fun listApps(args: JsonObject): JsonObject {
        args.only("query")
        ForegroundAppService.requireUnlocked(context)
        val query = if ("query" in args) args.string("query").trim() else ""
        val apps = pm.queryIntentActivities(launcherIntent(), 0).map {
            it.activityInfo.packageName to it.loadLabel(pm).toString()
        }.distinctBy { it.first }.filter { (pkg, label) -> pkg.contains(query, true) || label.contains(query, true) }.sortedBy { it.second }
        return buildJsonObject {
            put("total", apps.size)
            putJsonArray("apps") { apps.take(100).forEach { (pkg, label) -> addJsonObject { put("label", label); put("packageName", pkg) } } }
        }
    }

    private suspend fun waitForApp(task: Session, args: JsonObject): JsonObject {
        args.only("packageName", "timeoutSeconds")
        val pkg = args.string("packageName")
        val seconds = if ("timeoutSeconds" in args) args.integer("timeoutSeconds") else 15L
        if (seconds !in 1L..30L) throw ToolProblem("timeoutSeconds 范围为 1–30 秒。")
        val matched = awaitForeground(task, pkg, seconds * 1000L)
        return buildJsonObject { put("matched", matched); put("packageName", pkg) }
    }

    private suspend fun awaitForeground(task: Session, pkg: String, timeout: Long, opening: Boolean = false): Boolean {
        return pollForeground(timeout, SystemClock::elapsedRealtime, checkAllowed = {
            task.ensureActive()
            if (!opening) checkWaitAllowed()
        }) {
            val service = ForegroundAppService.requireConnected(context)
            val active = if (opening) {
                try { windowPolicy.checkedPackage(service) } catch (_: ScreenInTransition) { null }
            } else service.activePackage()
            active == pkg
        }
    }

    private suspend fun openApp(task: Session, args: JsonObject): JsonObject {
        args.only("packageName")
        val pkg = args.string("packageName")
        if (windowPolicy.restricted(pkg)) throw HumanActionRequired("请在手机上处理系统授权或设置界面，再继续任务。")
        val service = observePastSystemUi(targeted = true) {
            task.ensureActive()
            ForegroundAppService.requireConnected(context).also { windowPolicy.checkedPackage(it) }
        }
        val entry = pm.queryIntentActivities(launcherIntent(pkg), 0).firstOrNull()?.activityInfo
            ?: throw ToolProblem("未找到此包的可启动入口，请用 list_apps 核对包名。")
        task.snapshot = null
        SystemTools.prepareCrossAppWindow()
        service.startActivity(launcherIntent(pkg).setComponent(ComponentName(pkg, entry.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        task.afterInput()
        delay(400)
        val opened = observePastSystemUi(targeted = true) { awaitForeground(task, pkg, 4_000, opening = true) }
        if (!opened)
            throw ToolProblem("已请求启动 $pkg，等待前台窗口超时。请用 wait_for_app 或 read_screen 核实界面。")
        if (Build.VERSION.SDK_INT >= 34) observeWindow(task, pkg) { target ->
            screenshot(target, false)
            inspectTree(task, target)
        }
        return buildJsonObject { put("packageName", pkg); put("foreground", true) }
    }

    private fun navigateSystem(task: Session, name: String, args: JsonObject): JsonObject {
        args.only()
        val service = ForegroundAppService.requireConnected(context)
        val source = windowPolicy.checkedPackage(service) ?: throw ToolProblem("请先打开普通应用。")
        val action = if (name == "navigate_home") AccessibilityService.GLOBAL_ACTION_HOME else AccessibilityService.GLOBAL_ACTION_RECENTS
        task.snapshot = null
        task.afterInput()
        if (!service.performGlobalAction(action)) throw ToolProblem("系统未接受导航请求，请重新读取当前界面。")
        return buildJsonObject { put("requestAccepted", true); put("sourcePackage", source) }
    }

    private fun window(): Window {
        val service = ForegroundAppService.requireConnected(context)
        val activeRoot = service.identityRoot()
        windowPolicy.guard(service, activeRoot, allowChooser = true)
        val root = activeRoot ?: throw ScreenInTransition("当前没有可读取的活动窗口，请稍后重新读取。")
        val pkg = root.packageName?.toString() ?: throw ScreenInTransition("窗口尚未提供应用包名，请重新读取。")
        val windows = service.windows
        val win = windows.firstOrNull { it.id == root.windowId && it.isActive && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: throw ScreenInTransition("目标应用窗口尚未获得焦点，请重新读取。")
        val sharing = windowPolicy.isChooser(service, win.id, pkg)
        if (!sharing && (windowPolicy.restricted(pkg) || pm.queryIntentActivities(launcherIntent(pkg), 0).isEmpty()))
            throw ToolProblem("此系统界面需要用户操作，请返回普通应用。")
        val visible = Region().also(win::getRegionInScreen)
        val bounds = Rect(visible.bounds)
        windows.filter { it.layer > win.layer }.forEach {
            visible.op(Region().also(it::getRegionInScreen), Region.Op.DIFFERENCE)
        }
        if (visible.isEmpty) throw ScreenInTransition("活动窗口已被遮挡，请重新读取目标应用。")
        return Window(service, win.id, pkg, service.windowGeneration, bounds, visible, root)
    }

    private fun same(first: Window, current: Window) = first.id == current.id && first.pkg == current.pkg &&
        first.epoch == current.epoch && first.service === current.service && first.bounds == current.bounds && first.visible == current.visible

    // Avoid blinking on every tool call if the compact island sits outside the app
    // or wholly inside a system bar that window() already excludes. Use real window
    // regions rather than a status bar height: edge-to-edge and immersive apps vary.
    private fun canKeepIsland(island: Rect): Boolean {
        if (island.isEmpty) return false
        val windows = ForegroundAppService.requireConnected(context).windows
        val app = windows.firstOrNull {
            it.isActive && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return false
        val bounds = Region().also(app::getRegionInScreen).bounds
        if (bounds.isEmpty) return false
        if (!Rect.intersects(bounds, island)) return true
        return windows.any { above ->
            if (above.layer <= app.layer || above.type != AccessibilityWindowInfo.TYPE_SYSTEM) return@any false
            val cover = Region().also(above::getRegionInScreen)
            val bar = cover.bounds
            // An application overlay can itself be reported as TYPE_SYSTEM.
            bar.width() > island.width() && bar.left <= bounds.left && bar.right >= bounds.right &&
                !Region(island).op(cover, Region.Op.DIFFERENCE)
        }
    }

    // Start before computing visible regions and hold through gesture completion. Otherwise
    // the island can mask a toolbar node, change the snapshot bounds or receive the tap itself.
    private suspend fun <T> withWindow(task: Session, block: suspend (Window) -> T): T =
        TaskIsland.withHidden(::canKeepIsland) {
            task.ensureActive()
            block(window())
        }

    private suspend fun <T : Any> observeWindow(task: Session, pkg: String?, observe: suspend (Window) -> T): T {
        delay((task.settleUntil - SystemClock.elapsedRealtime()).coerceIn(0L, 400L))
        return observePastSystemUi(targeted = pkg != null && !windowPolicy.restricted(pkg)) {
            var pinned: Window? = null
            retryScreenObservation {
                withWindow(task) { target ->
                    pinned?.let {
                        if (it.id != target.id || it.pkg != target.pkg || it.service !== target.service)
                            throw ToolProblem("读取期间目标窗口已切换，请重新读取指定应用。")
                    }
                    if (pkg != null && target.pkg != pkg) throw ScreenInTransition("指定应用尚未在前台，请核对包名后重新读取。")
                    pinned = target
                    observe(target)
                }
            }
        }
    }

    private fun checkWindow(target: Window): Window = window().also {
        if (!same(target, it)) throw ScreenInTransition("窗口刚刚发生变化，请重新读取当前界面。")
    }

    private suspend fun inspectTree(task: Session, target: Window): Tree {
        task.ensureActive()
        val fresh = checkWindow(target)
        val result = withContext(Dispatchers.Default) { tree(fresh) }
        task.ensureActive()
        checkWindow(target)
        if (result.sensitive) throw HumanActionRequired("当前窗口含密码或敏感控件，请在手机上完成此步骤后继续。")
        return result
    }

    private suspend fun operate(task: Session, name: String, args: JsonObject): JsonObject {
        when (name) {
            "read_screen", "capture_screen" -> args.only("packageName")
            "tap_element", "long_press_element" -> args.only("elementId")
            "scroll" -> args.only("elementId", "direction")
            "set_text" -> args.only("elementId", "text")
            "type_focused_text" -> args.only("snapshotId", "text")
            "navigate_back" -> args.only("snapshotId")
            "tap_point", "long_press_point" -> args.only("snapshotId", "x", "y")
            "swipe_screen" -> args.only("snapshotId", "direction")
            else -> throw ToolProblem("未知屏幕工具。")
        }
        if (Build.VERSION.SDK_INT < 34) unsupportedAndroidVersion()
        val reading = name == "read_screen" || name == "capture_screen"
        if (reading) {
            task.snapshot = null
            val pkg = if ("packageName" in args) args.string("packageName") else null
            return observeWindow(task, pkg) { target -> sample(task, target, name, args, reading = true) }
        }
        return withWindow(task) { sample(task, it, name, args, reading = false) }
    }

    private suspend fun sample(task: Session, before: Window, name: String, args: JsonObject, reading: Boolean): JsonObject {
        val previous = task.snapshot
        val coordinateAction = name in setOf("tap_point", "long_press_point", "swipe_screen")
        val typing = name == "type_focused_text"
        if (!reading) {
            if (before.pkg == context.packageName) throw ToolProblem("请由用户操作 Prism 自身界面。")
            val token = if ("elementId" in args) args.string("elementId").substringBefore('.') else args.string("snapshotId")
            if (previous == null || previous.id != token || previous.service !== before.service || previous.window != before.id ||
                previous.pkg != before.pkg || previous.epoch != before.epoch || previous.bounds != before.bounds ||
                previous.visible != before.visible || SystemClock.elapsedRealtime() - previous.sampledAt > 120_000L) stale()
            if (coordinateAction && previous.visual == null) throw ToolProblem("此引用只有元素。请调用 capture_screen，使用返回图片的 snapshotId。")
        }
        // Accessibility nodes do not expose FLAG_SECURE. Ask Android to capture this specific window;
        // Android rejects secure windows before we read their text or submit an input action.
        screenshot(before, false)
        val initialEditor = before.service.focusedEditor(before.pkg)?.session
        // A normal window may show a password editor without setting FLAG_SECURE. Check both
        // sides of the image capture so a disappearing login form cannot leave its old pixels in a reply.
        val initialTree = inspectTree(task, before)
        val visual = coordinateAction || name == "capture_screen" || (typing && previous?.visual != null) ||
            (name == "read_screen" && screenReadNeedsImage(initialTree.rows.map { it.fields }))
        if (visual || typing) requireVisualTree(initialTree.complete)
        val frame = if (visual) screenshot(before, true) else null
        try {
            val current = checkWindow(before)
            val tree = if (visual) inspectTree(task, current) else initialTree
            val editor = current.service.focusedEditor(current.pkg)
            if (initialEditor != editor?.session) throw ScreenInTransition("输入焦点刚刚变化，请重新读屏。")
            if (visual) {
                requireVisualTree(tree.complete)
                if (tree.signature != initialTree.signature) throw ScreenInTransition("截图期间控件已变化，请重新读取。")
            }
            if (!reading && tree.signature != previous!!.signature) stale()
            val image = frame?.let { cropVisible(it, current) }
            try {
                val samples = image?.let(::thumbnail)
                if (reading) {
                    // Keep the page identity across an identical observation, but issue a fresh action token every time.
                    val eligibleEditor = editor?.session?.takeIf { tree.complete && current.pkg != context.packageName }
                    val samePage = task.lastObservation?.takeIf {
                        it.service === current.service && it.window == current.id && it.pkg == current.pkg &&
                            it.epoch == current.epoch && it.bounds == current.bounds && it.visible == current.visible &&
                            it.signature == tree.signature && it.editorSession == eligibleEditor && it.visual.contentEquals(samples)
                    }
                    val id = ScreenReference.next(samePage?.id, ++task.observationNumber)
                    val snapshot = Snapshot(id, current.service, current.id, current.pkg, current.epoch,
                        current.bounds, current.visible, tree.signature, SystemClock.elapsedRealtime(), eligibleEditor, samples)
                    val metadata = describe(snapshot, tree)
                    val result = if (image == null) metadata else JsonObject(metadata + encode(image))
                    checkWindow(current)
                    synchronized(this@ScreenTools) {
                        task.ensureActive()
                        task.snapshot = snapshot
                        task.lastObservation = snapshot
                    }
                    return result
                }
                task.snapshot = null
                task.ensureActive()
                val done = try {
                    when (name) {
                        "type_focused_text" -> {
                            // All checks and dispatch run on the service's main thread without suspension.
                            checkWindow(current)
                            val binding = current.service.focusedEditor(current.pkg)
                            requireSameEditor(previous!!.editorSession, binding?.session)
                            if (previous.visual != null && !sameInputFrame(previous.visual, samples!!)) stale()
                            val text = screenInputText(args, allowEmpty = false)
                            requireNotNull(binding).connection.commitText(text, 1, null)
                            return buildJsonObject {
                                put("inputRequested", true); put("requiresReadback", true); put("packageName", current.pkg)
                            }
                        }
                        "tap_point", "long_press_point", "swipe_screen" -> gesture(current, name, args, previous!!.visual!!, samples!!)
                        "navigate_back" -> current.service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        else -> elementAction(name, args, tree)
                    }
                } finally { task.afterInput() }
                if (!done) throw ToolProblem("应用未接受此操作，请重新读取当前界面。")
                return buildJsonObject { put("performed", true); put("packageName", current.pkg) }
            } finally { image?.recycle() }
        } finally { frame?.recycle() }
    }

    private suspend fun tree(win: Window): Tree {
        if (Build.VERSION.SDK_INT < 34) unsupportedAndroidVersion()
        val rows = mutableListOf<Row>()
        val budget = ScreenTreeBudget()
        var complete = true
        var sensitive = false
        var truncated = false
        val digest = MessageDigest.getInstance("SHA-256")
        val work = currentCoroutineContext()
        fun visit(node: AccessibilityNodeInfo, path: String, inheritedTap: Int?, depth: Int) {
            work.ensureActive()
            if (node.packageName?.toString() != win.pkg) { complete = false; return }
            val bounds = Rect().also(node::getBoundsInScreen)
            val visible = node.isVisibleToUser && Region(bounds).op(win.visible, Region.Op.INTERSECT)
            if (node.isPassword || node.isAccessibilityDataSensitive || isPasswordInput(node.inputType)) {
                if (visible) sensitive = true
                else if (node.childCount > 0) complete = false
                return
            }
            var tap = inheritedTap
            if (visible) {
                val actions = node.actionList.map { it.id }
                val click = node.isEnabled && AccessibilityNodeInfo.ACTION_CLICK in actions
                val longClick = node.isEnabled && AccessibilityNodeInfo.ACTION_LONG_CLICK in actions
                val edit = node.isEnabled && AccessibilityNodeInfo.ACTION_SET_TEXT in actions
                val scrollForward = node.isEnabled && AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actions
                val scrollBack = node.isEnabled && AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actions
                val text = node.text?.take(600)?.toString().orEmpty()
                val desc = node.contentDescription?.take(400)?.toString().orEmpty()
                val hint = node.hintText?.take(200)?.toString().orEmpty()
                val viewId = node.viewIdResourceName?.substringAfter(":id/")
                if (click || longClick || edit || scrollForward || scrollBack || text.isNotBlank() || desc.isNotBlank() || hint.isNotBlank() || viewId != null) {
                    val fields = buildJsonObject {
                        put("role", node.className?.toString()?.substringAfterLast('.').orEmpty())
                        if (viewId != null) put("viewId", viewId)
                        if (text.isNotBlank()) put("text", text)
                        if ((node.text?.length ?: 0) > text.length) put("textTruncated", true)
                        if (desc.isNotBlank()) put("description", desc)
                        if (hint.isNotBlank()) put("hint", hint)
                        if (click) put("clickable", true)
                        if (longClick) put("longClickable", true)
                        if (edit) put("editable", true)
                        if (node.isFocused) put("focused", true)
                        if (scrollForward) put("scrollForward", true)
                        if (scrollBack) put("scrollBackward", true)
                        if (node.isCheckable) put("checked", node.isChecked)
                        if (node.isSelected) put("selected", true)
                        if (!node.isEnabled) put("enabled", false)
                        putJsonArray("bounds") { add(bounds.left); add(bounds.top); add(bounds.right); add(bounds.bottom) }
                    }
                    digest.update("$path|$fields\n".toByteArray())
                    if (rows.size < MODEL_ROW_LIMIT) {
                        if (click) tap = rows.size
                        rows += Row(node, fields, tap)
                    } else truncated = true
                }
            }
            for (index in 0 until node.childCount) {
                if (sensitive) break
                if (depth >= 80 || !budget.takeNode()) { complete = false; break }
                val child = node.getChild(index)
                if (child == null) complete = false else visit(child, "$path/$index", tap, depth + 1)
            }
        }
        if (budget.takeNode()) visit(win.root, "", null, 0) else complete = false
        return Tree(rows, Base64.encodeToString(digest.digest(), Base64.NO_WRAP),
            complete && !budget.timedOut(), sensitive, truncated)
    }

    private fun describe(snapshot: Snapshot, tree: Tree) = buildJsonObject {
        put("packageName", snapshot.pkg); put("snapshotId", snapshot.id)
        put("snapshotMode", if (snapshot.visual == null) "elements" else "visual")
        put("focusedTextInput", snapshot.editorSession != null)
        if (snapshot.visual != null) putJsonArray("maskedAreas") {
            val bounds = snapshot.bounds
            val missing = Region(bounds).apply { op(snapshot.visible, Region.Op.DIFFERENCE) }
            val rectangles = RegionIterator(missing)
            val r = Rect()
            var count = 0
            while (count < 32 && rectangles.next(r)) {
                add(buildJsonArray {
                    add((r.left - bounds.left) * 1000 / bounds.width()); add((r.top - bounds.top) * 1000 / bounds.height())
                    add((r.right - bounds.left) * 1000 / bounds.width()); add((r.bottom - bounds.top) * 1000 / bounds.height())
                })
                count++
            }
        }
        put("truncated", !tree.complete || tree.truncated)
        putJsonArray("elements") { tree.rows.forEachIndexed { i, row -> addJsonObject {
            put("id", "${snapshot.id}.$i"); row.fields.forEach { (key, value) -> put(key, value) }
            if (row.tap != null && row.tap != i) put("tapId", "${snapshot.id}.${row.tap}")
        } } }
    }

    private fun elementAction(name: String, args: JsonObject, tree: Tree): Boolean {
        val index = args.string("elementId").substringAfter('.', "").toIntOrNull()?.takeIf { it in 0 until MODEL_ROW_LIMIT } ?: stale()
        val row = tree.rows.getOrNull(index) ?: stale()
        val node = row.node
        return when (name) {
            "tap_element" -> {
                val tap = row.tap ?: throw ToolProblem("此元素及其父级未提供点击操作，可用截图定位。")
                tree.rows[tap].node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            "long_press_element" -> {
                if (row.fields["longClickable"] != JsonPrimitive(true)) throw ToolProblem("此控件未提供长按操作，可用截图定位。")
                node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            }
            "set_text" -> {
                if (row.fields["editable"] != JsonPrimitive(true)) throw ToolProblem("该控件未提供文本编辑操作。")
                val value = screenInputText(args, allowEmpty = true)
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                })
            }
            else -> {
                val direction = args.string("direction")
                val (field, action) = when (direction) {
                    "forward" -> "scrollForward" to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    "backward" -> "scrollBackward" to AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    else -> throw ToolProblem("direction 应为 forward 或 backward。")
                }
                if (row.fields[field] != JsonPrimitive(true)) throw ToolProblem("该控件未提供此方向的滚动，可用截图滑动。")
                node.performAction(action)
            }
        }
    }

    private suspend fun screenshot(target: Window, pixels: Boolean): Bitmap? {
        if (Build.VERSION.SDK_INT < 34) unsupportedAndroidVersion()
        val service = target.service
        try {
            return screenshotPacer.capture({ checkWindow(target) }) {
                suspendCancellableCoroutine<Bitmap?> { cont ->
                    service.takeScreenshotOfWindow(target.id, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            result.hardwareBuffer.use { buffer ->
                                if (!cont.isActive) return
                                try {
                                    val bitmap = if (!pixels) null else {
                                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                            ?: throw ToolProblem("无法读取窗口图像。")
                                        try { hardware.copy(Bitmap.Config.ARGB_8888, false) ?: throw ToolProblem("无法复制窗口图像。") }
                                        finally { hardware.recycle() }
                                    }
                                    cont.resume(bitmap) { _, value, _ -> value?.recycle() }
                                } catch (e: Exception) { cont.resumeWithException(e) }
                            }
                        }
                        override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resumeWithException(ScreenshotFailure(errorCode)) }
                    })
                }
            }
        } catch (e: ScreenshotFailure) {
            throw when (e.code) {
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                    HumanActionRequired("应用保护了当前窗口，请在手机上完成此步骤后继续。")
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW,
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR ->
                    ScreenInTransition("Android 暂时无法截取该窗口（${e.code}），请重新读取。")
                else -> ToolProblem("Android 无法检查或截取此窗口（${e.code}），请检查无障碍授权。")
            }
        }
    }

    private fun cropVisible(frame: Bitmap, win: Window): Bitmap {
        if (Build.VERSION.SDK_INT < 34) unsupportedAndroidVersion()
        // A window capture starts at the window's surface, whereas accessibility gestures use display coordinates.
        val screen = Rect().also(win.root::getBoundsInScreen)
        val local = Rect().also(win.root::getBoundsInWindow)
        val originX: Int
        val originY: Int
        if (frame.width == win.bounds.width() && frame.height == win.bounds.height()) {
            originX = win.bounds.left; originY = win.bounds.top
        } else {
            originX = screen.left - local.left; originY = screen.top - local.top
            if (screen.width() != local.width() || screen.height() != local.height() ||
                !Rect(originX, originY, originX + frame.width, originY + frame.height).contains(win.bounds))
                throw ToolProblem("窗口截图与触摸区域无法对齐，请使用 read_screen 的元素控件。")
        }
        val w = win.bounds.width(); val h = win.bounds.height()
        val scale = minOf(1f, 1440f / maxOf(w, h))
        val output = Bitmap.createBitmap(maxOf(1, (w * scale).roundToInt()), maxOf(1, (h * scale).roundToInt()), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.BLACK)
        canvas.scale(output.width.toFloat() / w, output.height.toFloat() / h)
        canvas.translate(-win.bounds.left.toFloat(), -win.bounds.top.toFloat())
        val region = RegionIterator(win.visible); val area = Rect(); val source = Rect()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        while (region.next(area)) {
            source.set(area); source.offset(-originX, -originY)
            canvas.drawBitmap(frame, source, area, paint)
        }
        return output
    }

    private fun thumbnail(image: Bitmap): IntArray {
        val tiny = Bitmap.createScaledBitmap(image, 48, 48, true)
        return try { IntArray(48 * 48).also { tiny.getPixels(it, 0, 48, 0, 0, 48, 48) } }
        finally { if (tiny !== image) tiny.recycle() }
    }

    private suspend fun encode(image: Bitmap): JsonObject = withContext(Dispatchers.Default) {
        val bytes = ByteArrayOutputStream()
        if (!image.compress(Bitmap.CompressFormat.JPEG, 82, bytes)) throw ToolProblem("无法编码窗口图像。")
        buildJsonObject {
            put("mimeType", "image/jpeg"); put("data", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
            put("width", image.width); put("height", image.height)
        }
    }

    private suspend fun gesture(win: Window, name: String, args: JsonObject, oldPixels: IntArray, newPixels: IntArray): Boolean {
        val points = if (name != "swipe_screen") {
            val x = args.integer("x"); val y = args.integer("y")
            if (x !in 0..1000L || y !in 0..1000L) throw ToolProblem("x 和 y 使用 0–1000 的截图相对坐标。")
            listOf(x.toInt() to y.toInt())
        } else when (args.string("direction")) {
            "up" -> listOf(500 to 730, 500 to 300)
            "down" -> listOf(500 to 300, 500 to 730)
            "left" -> listOf(730 to 500, 300 to 500)
            "right" -> listOf(300 to 500, 730 to 500)
            else -> throw ToolProblem("滑动方向为 up、down、left 或 right，表示手指移动方向。")
        }
        val path = Path(); val covered = Rect()
        points.forEachIndexed { index, (x, y) ->
            if (!sameScreenPatch(oldPixels, newPixels, x, y)) stale()
            val px = win.bounds.left + ((win.bounds.width() - 1) * x / 1000f).roundToInt()
            val py = win.bounds.top + ((win.bounds.height() - 1) * y / 1000f).roundToInt()
            if (index == 0) { path.moveTo(px.toFloat(), py.toFloat()); covered.set(px, py, px + 1, py + 1) }
            else { path.lineTo(px.toFloat(), py.toFloat()); covered.union(Rect(px, py, px + 1, py + 1)) }
        }
        if (Region(covered).op(win.visible, Region.Op.DIFFERENCE)) throw ToolProblem("触摸位置被其他窗口遮挡，请重新截图选点。")
        val duration = when (name) {
            "long_press_point" -> ViewConfiguration.getLongPressTimeout().toLong() + 150L
            "swipe_screen" -> 350L
            else -> 60L
        }
        val gesture = GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY)
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        return suspendCancellableCoroutine { cont ->
            val sent = win.service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!sent && cont.isActive) cont.resume(false)
        }
    }

    companion object {
        private fun unsupportedAndroidVersion(): Nothing =
            throw ToolProblem("Android 14 及以上支持逐窗口检查安全截屏标记。此设备可查询、等待和打开应用。")
        private fun stale(): Nothing = throw ToolProblem("此屏幕引用已过期或内容已变化，请重新调用 read_screen 或 capture_screen。")
        private val element = schemaField("string", "上一次 read_screen 返回的元素 id 或 tapId。")
        private val snapshot = schemaField("string", "最近一次观察的 snapshotId。坐标操作直接使用附图且 snapshotMode=visual 的回复，无需再截图。")
        private val pkg = schemaField("string", "应用的完整包名，例如 com.tencent.mobileqq。")
        val definitions = listOf(
            tool("list_apps", "列出本机可启动应用及包名，可按名称或包名搜索。", mapOf("query" to schemaField("string", "例如 QQ。")), setOf("query")),
            tool("open_app", "通过桌面入口打开指定应用并检查前台包名。", mapOf("packageName" to pkg)),
            tool("wait_for_app", "等待用户切换到指定应用，仅观察前台包名。匹配只证明该应用在前台。", mapOf("packageName" to pkg,
                "timeoutSeconds" to schemaField("integer", "1–30 秒，默认 15 秒。")), setOf("timeoutSeconds")),
            tool("read_screen", "读取当前窗口。指定 packageName 可核对目标。没有可读文字时自动附图，snapshotMode=visual 可直接按图操作。focusedTextInput 表示当前输入框可通过 type_focused_text 键入，即使元素为空。每次读取或截图会替换旧引用，每次操作后重新读取。", mapOf("packageName" to pkg), setOf("packageName")),
            tool("capture_screen", "读取当前可见窗口的 JPEG、可用元素和同一个 snapshotId。可直接用本次结果操作。指定 packageName 可核对目标。", mapOf("packageName" to pkg), setOf("packageName")),
            tool("tap_element", "点击元素或其可点击父级，操作后重新读屏。", mapOf("elementId" to element)),
            tool("scroll", "滚动具有 scrollForward 或 scrollBackward 的元素。", mapOf("elementId" to element,
                "direction" to schemaField("string", "forward 往后看，backward 往前看。"))),
            tool("set_text", "替换 editable 控件中的文字，传空字符串可清空。", mapOf("elementId" to element, "text" to schemaField("string", "要填入的文字。"))),
            tool("type_focused_text", "向已聚焦的输入框在光标处键入文字，可替换选区。适用于微信等看得到输入框却没有 editable 元素的页面。先点输入框，重新读屏确认 focusedTextInput=true，再用该 snapshotId。返回后回读草稿，核实后再单独发送。", mapOf(
                "snapshotId" to snapshot, "text" to schemaField("string", "要键入的非空原文，保留空格与换行。"))),
            tool("navigate_back", "在最近读取的窗口内执行 Android 返回。", mapOf("snapshotId" to snapshot)),
            tool("navigate_home", "回到系统桌面，需要用户开启 Prism 无障碍服务。"),
            tool("navigate_recents", "打开系统最近任务，由用户选择应用。需要用户开启 Prism 无障碍服务。"),
            tool("long_press_element", "长按标为 longClickable 的控件，随后重新读屏查看菜单。", mapOf("elementId" to element)),
            tool("long_press_point", "长按截图中的位置，随后重新读屏查看结果。", mapOf("snapshotId" to snapshot,
                "x" to schemaField("integer", "截图水平方向的相对坐标 0–1000。"), "y" to schemaField("integer", "截图垂直方向的相对坐标 0–1000。"))),
            tool("tap_point", "按截图定位点击。左上角为 (0,0)，右下角为 (1000,1000)。", mapOf("snapshotId" to snapshot,
                "x" to schemaField("integer", "截图水平方向的相对坐标 0–1000。"), "y" to schemaField("integer", "截图垂直方向的相对坐标 0–1000。"))),
            tool("swipe_screen", "在截图中央滑动，适用于无滚动节点的自绘列表，操作后重新读屏。", mapOf("snapshotId" to snapshot,
                "direction" to schemaField("string", "手指移动方向 up、down、left 或 right。")))
        )
    }
}

internal const val MODEL_ROW_LIMIT = 180

internal class ScreenshotFailure(val code: Int) : Exception()

/** Serialized by the screen mutex. Count from the last attempt even if Android rejected it. */
internal class ScreenshotPacer(private val nowMillis: () -> Long, private val waitMillis: suspend (Long) -> Unit) {
    private var lastAttemptAt: Long? = null
    private var interval = 350L

    suspend fun <T> capture(checkWindow: () -> Unit, take: suspend () -> T): T {
        var retrying = false
        while (true) {
            lastAttemptAt?.let { previous ->
                val remaining = previous + interval - nowMillis()
                if (remaining > 0) waitMillis(remaining)
            }
            checkWindow()
            lastAttemptAt = nowMillis()
            try {
                return take()
            } catch (e: ScreenshotFailure) {
                if (e.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ||
                    (retrying && interval == MAX_INTERVAL)) throw e
                retrying = true
                interval = minOf(interval * 2, MAX_INTERVAL)
            }
        }
    }

    private companion object { const val MAX_INTERVAL = 1_250L }
}

internal suspend fun pollForeground(timeout: Long, nowMillis: () -> Long, checkAllowed: () -> Unit,
                                    matches: () -> Boolean): Boolean {
    val until = nowMillis() + timeout
    do {
        checkAllowed()
        if (matches()) {
            checkAllowed()
            return true
        }
        delay(250)
    } while (nowMillis() < until)
    checkAllowed()
    return false
}

/** Count every requested child, including missing nodes from a changing accessibility provider. */
internal class ScreenTreeBudget(private val nowNanos: () -> Long = System::nanoTime) {
    private val started = nowNanos()
    private var remaining = 2_048
    fun timedOut() = nowNanos() - started >= 2_500_000_000L
    fun takeNode(): Boolean {
        if (remaining == 0 || timedOut()) return false
        remaining--
        return true
    }
}

internal class ScreenInTransition(message: String) : Exception(message)

internal class SystemUiObstruction(message: String) : HumanActionRequired(message)

internal fun systemUiHandoff(activity: String?, title: CharSequence?): HumanActionRequired {
    val identity = "${activity.orEmpty()} ${title ?: ""}".lowercase()
    if (listOf("keyguard", "biometric", "credential", "authcontainer").any(identity::contains))
        return HumanActionRequired("请完成手机上的安全验证，再继续任务。")
    val shade = listOf("notificationshade", "notification shade", "quick settings", "通知栏", "通知中心", "通知面板", "控制中心", "快捷设置")
    return SystemUiObstruction(if (shade.any(identity::contains)) "请收起通知栏或快捷设置，再继续任务。"
        else "请先处理遮挡目标应用的系统窗口，再继续任务。")
}

/** Retry only observations for an explicit target. Input and external launches must never be replayed. */
internal suspend fun <T> observePastSystemUi(targeted: Boolean, observe: suspend () -> T): T {
    var retries = 0
    while (true) {
        try { return observe() }
        catch (e: SystemUiObstruction) {
            if (!targeted || retries == 6) throw e
            retries++
            delay(250)
        }
    }
}

/** Only a read-only observation belongs in this block. Input and app launching run once outside it. */
internal suspend fun <T : Any> retryScreenObservation(attemptTimeoutMillis: Long = 10_500L, observe: suspend () -> T): T {
    repeat(3) { attempt ->
        try {
            return withTimeoutOrNull(attemptTimeoutMillis) { observe() }
                ?: throw ScreenInTransition("读取目标窗口超时，请重新读取。")
        } catch (e: ScreenInTransition) {
            if (attempt == 2) throw ToolProblem(e.message.orEmpty())
            delay(250L * (attempt + 1))
        }
    }
    error("unreachable")
}

internal fun screenReadNeedsImage(fields: List<JsonObject>) = fields.none {
    "text" in it || "hint" in it || "description" in it
}

internal fun requireVisualTree(complete: Boolean) {
    if (!complete) throw ToolProblem("未能检查全部可见控件，当前无法提供截图。请重新读取当前窗口。")
}

internal fun isAppLockUi(pkg: String, activity: String?): Boolean {
    val name = activity.orEmpty().lowercase()
    return pkg.substringAfterLast('.') in setOf("applock", "applocker") ||
        ".applock." in name || ".applocker." in name ||
        name.substringAfterLast('.') in setOf("confirmaccesscontrol", "applockactivity", "appunlockpasswordactivity",
            "applockpasswordactivity", "applockverificationactivity")
}

internal fun protectedUiPackage(pkg: String): Boolean = pkg == "android" || pkg == "com.android.systemui" || pkg in setOf(
    "com.android.settings", "com.miui.securitycenter", "com.coloros.safecenter", "com.oplus.safecenter",
    "com.huawei.systemmanager", "com.samsung.android.biometrics.app.setting"
) || pkg.substringAfterLast('.') in setOf("permissioncontroller", "packageinstaller", "credentialmanager", "intentresolver")

internal fun isPasswordInput(inputType: Int): Boolean {
    val type = inputType and 15
    val variation = inputType and 0xff0
    return (type == 1 && variation in setOf(0x80, 0x90, 0xe0)) || (type == 2 && variation == 0x10)
}

internal fun canTypeInEditor(target: String, editorPackage: String?, inputType: Int): Boolean {
    if (target != editorPackage) return false
    if (isPasswordInput(inputType)) throw HumanActionRequired("当前输入框用于密码或安全验证，请在手机上完成此步骤后继续。")
    // TYPE_NULL is also used for placeholder connections that cannot receive text.
    return (inputType and android.text.InputType.TYPE_MASK_CLASS) in 1..4
}

internal fun requireSameEditor(observed: Long?, current: Long?) {
    if (observed == null) throw ToolProblem("上次读屏未发现已聚焦的输入框。请根据截图点击输入区，再次读取目标应用。")
    if (observed != current) throw ToolProblem("输入框或光标已变化，请重新读屏并核对草稿。")
}

internal fun screenInputText(args: JsonObject, allowEmpty: Boolean): String {
    val value = (args["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw ToolProblem("text 需要字符串。")
    if (!allowEmpty && value.isEmpty()) throw ToolProblem("要键入的文字不能为空。")
    if (value.length > 8000) throw ToolProblem("单次输入最多 8000 个字符。")
    return value
}

/** Ignore cursor blinking, but ask for a new observation if the visible conversation changed. */
internal fun sameInputFrame(before: IntArray, after: IntArray): Boolean {
    if (before.size != after.size || before.isEmpty()) return false
    var changed = 0
    for (i in before.indices) {
        val p = before[i]; val q = after[i]
        if (abs((p and 255) - (q and 255)) > 24 ||
            abs(((p ushr 8) and 255) - ((q ushr 8) and 255)) > 24 ||
            abs(((p ushr 16) and 255) - ((q ushr 16) and 255)) > 24) changed++
    }
    return changed <= before.size / 100
}

/** Compare a small area around the requested target so unrelated animations do not invalidate a tap. */
internal fun sameScreenPatch(before: IntArray, after: IntArray, x: Int, y: Int): Boolean {
    val centerX = x * 47 / 1000; val centerY = y * 47 / 1000
    var total = 0; var count = 0
    for (j in maxOf(0, centerY - 2)..minOf(47, centerY + 2)) for (i in maxOf(0, centerX - 2)..minOf(47, centerX + 2)) {
        val p = before[j * 48 + i]; val q = after[j * 48 + i]
        for (shift in listOf(0, 8, 16)) total += abs(((p ushr shift) and 255) - ((q ushr shift) and 255))
        count += 3
    }
    return total <= 10 * count
}
