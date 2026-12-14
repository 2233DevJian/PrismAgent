package dev.prism.agent.tools

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.annotation.TargetApi
import android.app.KeyguardManager
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Remembers recent window identities only. Content is queried on demand by the active task. */
class ForegroundAppService : AccessibilityService() {
    private var editorSession = 0L
    internal var windowGeneration = 0L
        private set
    internal data class Identity(val pkg: String, val activity: String?)
    private val identities = LinkedHashMap<Int, Identity>(16, 0.75f, true)
    internal fun identity(windowId: Int) = identities[windowId]

    override fun onServiceConnected() { super.onServiceConnected(); connected = this; bound.value = true }
    @TargetApi(33)
    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            editorSession++
        }
        override fun onFinishInput() {
            editorSession++
            super.onFinishInput()
        }
        override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                       candidatesStart: Int, candidatesEnd: Int) {
            if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) editorSession++
        }
    }

    internal data class FocusedEditor(val session: Long, val connection: InputMethod.AccessibilityInputConnection)

    @TargetApi(33)
    internal fun focusedEditor(target: String): FocusedEditor? {
        val method = inputMethod ?: return null
        if (!method.currentInputStarted || target == packageName) return null
        val editor = method.currentInputEditorInfo ?: return null
        if (!canTypeInEditor(target, editor.packageName, editor.inputType)) return null
        return method.currentInputConnection?.let { FocusedEditor(editorSession, it) }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            windowGeneration++
            val pkg = event.packageName?.toString()
            if (pkg == null) identities.remove(event.windowId)
            else if (event.windowId >= 0) {
                identities[event.windowId] = Identity(pkg, event.className?.toString())
                if (identities.size > 16) identities.remove(identities.keys.first())
            }
        } else if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0) {
            identities.remove(event.windowId)
        }
    }
    override fun onInterrupt() { windowGeneration++; identities.clear() }
    override fun onUnbind(intent: Intent?): Boolean { disconnect(); return super.onUnbind(intent) }
    override fun onDestroy() { disconnect(); super.onDestroy() }
    private fun disconnect() {
        identities.clear()
        if (connected === this) { connected = null; bound.value = false }
    }

    // Package/window checks do not need Android to prefetch descendant nodes.
    internal fun identityRoot() =
        if (Build.VERSION.SDK_INT >= 33) getRootInActiveWindow(0) else rootInActiveWindow

    @Suppress("DEPRECATION")
    internal fun activePackage(): String? {
        val root = identityRoot() ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    companion object {
        @Volatile private var connected: ForegroundAppService? = null
        private val bound = MutableStateFlow(false)
        internal val binding = bound.asStateFlow()

        internal fun accessLabel(context: Context): String {
            if (connected != null) return "已连接"
            val enabled = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            } catch (_: SecurityException) { return "请查看系统授权" }
            val own = ComponentName(context, ForegroundAppService::class.java)
            return if (enabled.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == own })
                "等待系统连接" else "未开启"
        }

        internal fun requireUnlocked(context: Context) {
            if (context.getSystemService(PowerManager::class.java)?.isInteractive != true ||
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false)
                throw HumanActionRequired("请点亮并解锁手机，然后继续任务。")
        }

        internal fun requireConnected(context: Context): ForegroundAppService {
            requireUnlocked(context)
            return connected ?: throw HumanActionRequired("Prism 无障碍服务状态为「${accessLabel(context)}」。请在系统无障碍设置确认开启；长时间未连接时可关开一次，再回复原任务。")
        }

        internal fun currentPackage(context: Context): String = requireConnected(context).activePackage()
            ?: throw ToolProblem("当前没有可读取的活动窗口。")
    }
}

/** Shared by screen actions and intents launched from a background service. Call on the main thread. */
internal class ScreenWindowPolicy(context: Context) {
    private val pm = context.packageManager
    private val settingsPackages by lazy { pm.queryIntentActivities(Intent(Settings.ACTION_SETTINGS), 0).map { it.activityInfo.packageName }.toSet() }
    private val permissionUi by lazy { Intent("android.content.pm.action.REQUEST_PERMISSIONS").resolveActivity(pm)?.packageName }
    private val chooser by lazy { Intent(Intent.ACTION_CHOOSER).resolveActivity(pm) }
    fun restricted(pkg: String) = protectedUiPackage(pkg) || pkg == permissionUi || pkg in settingsPackages

    fun isChooser(service: ForegroundAppService, id: Int, pkg: String): Boolean {
        val identity = service.identity(id) ?: return false
        return chooser?.let { pkg == it.packageName && identity.pkg == pkg && identity.activity == it.className } == true
    }

    @Suppress("DEPRECATION")
    fun checkedPackage(service: ForegroundAppService): String? {
        val root = service.identityRoot()
        return try {
            guard(service, root)
            root?.packageName?.toString()
        } finally { root?.recycle() }
    }

    fun guard(service: ForegroundAppService, root: AccessibilityNodeInfo?, allowChooser: Boolean = false) {
        val id = root?.windowId ?: service.windows.firstOrNull { it.isActive && it.isFocused }?.id ?: return
        val identity = service.identity(id)
        val pkg = root?.packageName?.toString() ?: identity?.pkg ?: return
        val activity = identity?.takeIf { it.pkg == pkg }?.activity
        if (allowChooser && isChooser(service, id, pkg)) return
        val appLock = isAppLockUi(pkg, activity)
        if (!appLock && !restricted(pkg)) return
        val focused = service.windows.firstOrNull { it.isActive && it.isFocused }
        if ((focused != null && focused.id != id) || (focused == null && activity == null))
            throw ScreenInTransition("系统窗口正在切换，请重新读取。")
        if (appLock) throw HumanActionRequired("请在手机上解开应用锁，再继续任务。")
        if (pkg == "com.android.systemui") throw systemUiHandoff(activity, focused?.title)
        throw HumanActionRequired("请在手机上处理当前的系统授权、安全验证或设置，然后继续任务。")
    }
}
