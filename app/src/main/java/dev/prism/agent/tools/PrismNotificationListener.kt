package dev.prism.agent.tools

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.*

/** Keep only the bound service. Query the system's active list on an explicit tool invocation. */
class PrismNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() { super.onListenerConnected(); connected = this }
    override fun onListenerDisconnected() { if (connected === this) connected = null; super.onListenerDisconnected() }
    override fun onDestroy() { if (connected === this) connected = null; super.onDestroy() }

    companion object {
        @Volatile internal var connected: PrismNotificationListener? = null
            private set
    }
}

// Android keys can contain contact names in tags. An ephemeral key also prevents offline guessing of those tags.
private val processKey by lazy { SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "HmacSHA256") }
internal fun notificationKey(raw: String): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(processKey) }
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(raw.toByteArray(Charsets.UTF_8)))
}

internal fun sameNotification(raw: String, posted: Long, key: String, requestedTime: Long) =
    posted == requestedTime && notificationKey(raw) == key

private val knownCategories = setOf("alarm", "call", "email", "err", "event", "location_sharing", "missed_call", "msg", "navigation",
    "progress", "promo", "recommendation", "reminder", "service", "social", "status", "stopwatch", "sys", "transport", "voicemail", "workout")

internal class NotificationTools(private val context: Context) {
    private fun granted() = context.getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(ComponentName(context, PrismNotificationListener::class.java))
    private fun visible(entry: StatusBarNotification) = entry.user == Process.myUserHandle() &&
        entry.notification.visibility != Notification.VISIBILITY_SECRET
    private fun dismissible(entry: StatusBarNotification) = entry.isClearable && entry.packageName != context.packageName &&
        entry.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0

    fun call(name: String, args: JsonObject): JsonObject {
        val access = granted()
        val listener = PrismNotificationListener.connected
        if (name == "get_notification_access") return buildJsonObject {
            put("granted", access); put("connected", listener != null)
            put("howToEnable", "在 Prism 的权限设置中打开 Android 通知使用权页面，选择 Prism 并按系统提示授权。")
        }
        if (!access) throw ToolProblem("请在 Android 的通知使用权页面授权 Prism。")
        if (listener == null) throw ToolProblem("通知服务尚未连接，请稍候重试，或在系统中检查 Prism 通知使用权。")
        val active = listener.activeNotifications ?: throw ToolProblem("Android 暂未提供活动通知，请稍后重试。")
        if (name == "list_active_notifications") {
            val pkg = if ("packageName" in args) args.toolText("packageName", 256) else null
            val limit = if ("limit" in args) args.toolInt("limit", 1..60) else 20
            val entries = active.filter { visible(it) && (pkg == null || pkg == it.packageName) }.sortedByDescending { it.postTime }
            return buildJsonObject {
                put("total", entries.size); put("truncated", entries.size > limit)
                putJsonArray("notifications") {
                    entries.take(limit).forEach { entry -> addJsonObject {
                        val n = entry.notification
                        put("key", notificationKey(entry.key)); put("postTimeMillis", entry.postTime)
                        put("packageName", entry.packageName); put("category", n.category?.takeIf { it in knownCategories } ?: "other")
                        put("canDismiss", dismissible(entry)); put("ongoing", entry.isOngoing)
                        // A public title or app-provided publicVersion can still contain a login code or private text.
                        // For an explicitly public progress notification expose only the bounded numeric percentage.
                        if (n.visibility == Notification.VISIBILITY_PUBLIC && n.category == Notification.CATEGORY_PROGRESS) {
                            val max = n.extras?.getInt(Notification.EXTRA_PROGRESS_MAX) ?: 0
                            val current = n.extras?.getInt(Notification.EXTRA_PROGRESS, -1) ?: -1
                            if (max > 0 && current in 0..max && n.extras?.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE) != true)
                                put("progressPercent", current * 100L / max)
                        }
                    } }
                }
            }
        }
        val key = args.toolText("key", 64)
        val posted = args.integer("postTimeMillis")
        val original = active.singleOrNull { visible(it) && sameNotification(it.key, it.postTime, key, posted) }
            ?: throw ToolProblem("匹配的通知已消失或更新，请重新列出。")
        if (!dismissible(original)) throw ToolProblem("此通知无法逐项清除。")
        // Fetch only the exact platform key once more immediately before cancellation. Android cancelNotification
        // accepts a key only, so a verified atomic compare-and-delete is not available.
        val keys = arrayOf(original.key)
        val current = listener.getActiveNotifications(keys)?.singleOrNull()
        if (current == null || !visible(current) || !dismissible(current) || !sameNotification(current.key, current.postTime, key, posted))
            throw ToolProblem("通知已改变，请重新列出。")
        ForegroundAppService.requireUnlocked(context)
        listener.cancelNotification(current.key)
        return buildJsonObject { put("status", "dismiss_requested"); put("key", key); put("postTimeMillis", posted) }
    }

    companion object {
        val definitions = listOf(
            tool("get_notification_access", "查询用户授予的通知使用权和服务连接状态。"),
            tool("list_active_notifications", "按发布时间列出本用户当前通知的包名、类别和可清除状态。公开进度通知可含百分比。", mapOf(
                "packageName" to schemaField("string", "可选，按完整来源包名过滤。"),
                "limit" to schemaField("integer", "条数 1–60，默认 20。")), setOf("packageName", "limit")),
            tool("dismiss_notification", "按清单中的精确 key 和发布时间向 Android 请求清除一条通知，再次列出可核对。", mapOf(
                "key" to schemaField("string", "可清除通知的完整 key。"),
                "postTimeMillis" to schemaField("integer", "同一通知清单行的 postTimeMillis。")))
        )
    }
}
