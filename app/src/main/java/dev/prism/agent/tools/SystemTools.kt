package dev.prism.agent.tools

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

internal class SystemTools(private val context: Context) {
    private val notificationTools = NotificationTools(context)
    private val windowPolicy = ScreenWindowPolicy(context)
    private val generation = AtomicLong()

    fun endTask() { generation.incrementAndGet() }

    internal fun launchUserInterface(intent: Intent): JsonObject = onMain { handoff(intent) }

    fun call(name: String, args: JsonObject): JsonObject {
        val fields = acceptedFields[name] ?: throw ToolProblem("未知系统工具。")
        if (args.keys.any { it !in fields }) throw ToolProblem("参数中有工具未声明的字段。")
        ForegroundAppService.requireUnlocked(context)
        return when (name) {
            "get_device_info" -> deviceInfo()
            "get_power_status" -> power()
            "get_storage_status" -> storage()
            "get_network_status" -> network()
            "get_notification_access", "list_active_notifications", "dismiss_notification" -> notificationTools.call(name, args)
            "get_current_location" -> {
                val requestGeneration = generation.get()
                readCurrentLocation(context) { generation.get() == requestGeneration && focusedActivity() != null }
            }
            "get_volume", "set_volume" -> volume(name, args)
            "find_contacts" -> {
                val query = args.toolText("query", 120).trim()
                val limit = if ("limit" in args) args.toolInt("limit", 1..20) else 5
                if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
                    throw ToolProblem("请在 Prism 中允许读取联系人后重试。")
                findLocalContacts(context.contentResolver, query, limit)
            }
            "read_clipboard_text", "write_clipboard_text" -> onMain { clipboard(name, args) }
            else -> {
                val intent = SystemIntentTools.build(name, args)
                launchUserInterface(intent)
            }
        }
    }

    private fun deviceInfo(): JsonObject {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        return buildJsonObject {
            put("manufacturer", Build.MANUFACTURER); put("model", Build.MODEL)
            put("androidVersion", Build.VERSION.RELEASE); put("sdk", Build.VERSION.SDK_INT)
            put("locales", context.resources.configuration.locales.toLanguageTags())
            put("totalMemoryBytes", memory.totalMem); put("availableMemoryBytes", memory.availMem)
            put("lowMemory", memory.lowMemory)
        }
    }

    private fun power(): JsonObject {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: throw ToolProblem("系统未提供电池数据。")
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return buildJsonObject {
            if (scale > 0 && level in 0..scale) put("percent", level * 100L / scale)
            put("status", when (battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
                BatteryManager.BATTERY_STATUS_FULL -> "full"
                else -> "unknown"
            })
            battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1).takeIf { it >= 0 }?.let { put("pluggedIn", it != 0) }
            put("powerSaveMode", context.getSystemService(PowerManager::class.java).isPowerSaveMode)
        }
    }

    private fun storage(): JsonObject {
        val fs = StatFs(context.filesDir.absolutePath)
        return buildJsonObject {
            put("volume", "app_data_volume"); put("totalBytes", fs.totalBytes); put("availableBytes", fs.availableBytes)
        }
    }

    private fun network(): JsonObject {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val active = manager.activeNetwork
        val capabilities = active?.let(manager::getNetworkCapabilities)
        return buildJsonObject {
            put("hasDefaultNetwork", active != null); put("capabilitiesAvailable", capabilities != null)
            if (capabilities != null) {
                putJsonArray("transports") {
                    for ((type, label) in transports) if (capabilities.hasTransport(type)) add(label)
                }
                put("internetCapability", capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                put("validated", capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                put("captivePortal", capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL))
                put("metered", !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            }
        }
    }

    private fun volume(name: String, args: JsonObject): JsonObject {
        val streamName = args.string("stream")
        val stream = streams[streamName] ?: throw ToolProblem("不支持该音量通道。")
        val audio = context.getSystemService(AudioManager::class.java)
        val min = audio.getStreamMinVolume(stream)
        val max = audio.getStreamMaxVolume(stream)
        val requested = if (name == "set_volume") args.toolInt("level", min..max) else null
        if (requested != null) {
            if (audio.isVolumeFixed) throw ToolProblem("此设备使用固定音量。")
            try { audio.setStreamVolume(stream, requested, 0) }
            catch (_: SecurityException) { throw ToolProblem("Android 因设备策略或勿扰模式限制拒绝更改音量。可打开 volume 设置面板手动调节。") }
        }
        val actual = audio.getStreamVolume(stream)
        return buildJsonObject {
            put("stream", streamName); put("min", min); put("max", max); put("level", actual)
            put("fixed", audio.isVolumeFixed); put("muted", audio.isStreamMute(stream))
            if (requested != null) { put("requestedLevel", requested); put("matched", actual == requested) }
        }
    }

    private fun handoff(intent: Intent): JsonObject {
        ForegroundAppService.requireUnlocked(context)
        val activity = focusedActivity()
        val launcher = activity ?: ForegroundAppService.requireConnected(context).also { service ->
            try { windowPolicy.checkedPackage(service) }
            catch (e: ScreenInTransition) { throw ToolProblem(e.message.orEmpty()) }
                ?: throw ToolProblem("请先切回 Prism 或普通应用，再打开此界面。")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            if (launcher is dev.prism.agent.MainActivity) launcher.launchAgentActivity(intent)
            else launcher.startActivity(intent)
        }
        catch (_: ActivityNotFoundException) { throw ToolProblem("此设备没有可处理该请求的应用或系统页面。") }
        catch (_: SecurityException) { throw ToolProblem("系统拒绝打开此界面。请检查相应权限和设备策略。") }
        return buildJsonObject {
            put("status", "launch_requested"); put("action", intent.action)
            put("completionVerified", false)
        }
    }

    private fun clipboard(name: String, args: JsonObject): JsonObject {
        ForegroundAppService.requireUnlocked(context)
        val activity = focusedActivity() ?: throw ToolProblem("请将 Prism 切到前台并保持窗口获得焦点，然后重试剪贴板工具。")
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        if (name == "write_clipboard_text") {
            val value = args.toolText("text", 16000)
            clipboard.setPrimaryClip(ClipData.newPlainText("Prism", value))
            return buildJsonObject { put("status", "written"); put("length", value.length) }
        }
        val clip = clipboard.primaryClip ?: throw ToolProblem("剪贴板为空或系统限制了读取。")
        if (clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true)
            throw ToolProblem("此剪贴内容已被来源应用标记为敏感。")
        val value = if (clip.itemCount > 0) clip.getItemAt(0).text else null
        if (value == null) throw ToolProblem("当前剪贴内容没有可读取的文本。")
        return buildJsonObject {
            put("text", value.take(16000).toString()); put("truncated", value.length > 16000)
        }
    }

    private fun <T> onMain(block: () -> T): T = if (Looper.myLooper() == Looper.getMainLooper()) block()
        else runBlocking(Dispatchers.Main.immediate) { block() }

    companion object {
        private var foreground = WeakReference<Activity>(null)
        // Both this callback and focusedActivity run on the main thread.
        fun setForegroundActivity(activity: Activity, focused: Boolean) {
            if (focused) foreground = WeakReference(activity)
            else if (foreground.get() === activity) foreground.clear()
        }

        private fun focusedActivity() = foreground.get()?.takeIf { !it.isFinishing && !it.isDestroyed && it.hasWindowFocus() }
        internal fun prepareCrossAppWindow() { (focusedActivity() as? dev.prism.agent.MainActivity)?.prepareCrossAppWindow() }
        private val transports = mapOf(NetworkCapabilities.TRANSPORT_WIFI to "wifi", NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet", NetworkCapabilities.TRANSPORT_BLUETOOTH to "bluetooth",
            NetworkCapabilities.TRANSPORT_VPN to "vpn", NetworkCapabilities.TRANSPORT_USB to "usb")
        private val streams = mapOf("media" to AudioManager.STREAM_MUSIC, "alarm" to AudioManager.STREAM_ALARM,
            "ring" to AudioManager.STREAM_RING, "notification" to AudioManager.STREAM_NOTIFICATION)
        private val streamField = schemaField("string", streams.keys.joinToString("、"))
        val definitions: List<JsonObject> = listOf(
            tool("get_device_info", "读取手机型号、Android 版本、语言和内存概况。"),
            tool("get_power_status", "读取电量、充电状态和省电模式。"),
            tool("get_storage_status", "读取 Prism 数据所在存储卷的总字节数与当前可用字节数。"),
            tool("get_network_status", "读取默认网络类型、系统联网验证、计量状态和登录门户状态。"),
            tool("get_current_location", "按用户要求，在 Prism 有焦点且有使用期间定位权限时获取一次当前位置，返回观测时间、精度及经纬度。"),
            tool("get_volume", "读取指定音量通道的当前值、上下限和静音状态。", mapOf("stream" to streamField)),
            tool("set_volume", "设置指定通道的音量档位并回读实际值，请先用 get_volume 查看范围。", mapOf(
                "stream" to streamField, "level" to schemaField("integer", "设备支持的音量档位。"))),
            tool("find_contacts", "按关键词查找本机联系人及其电话号码和邮箱。需要用户授予读取联系人权限。", mapOf(
                "query" to schemaField("string", "姓名或通讯录支持的搜索词。"),
                "limit" to schemaField("integer", "返回人数，默认 5，最多 20。")), setOf("limit")),
            tool("read_clipboard_text", "在 Prism 有焦点时读取剪贴板首项文字，最多返回 16000 字符。"),
            tool("write_clipboard_text", "在 Prism 有焦点时把文本复制到剪贴板。", mapOf("text" to schemaField("string", "最多 16000 个字符。")))
        ) + SystemIntentTools.definitions + NotificationTools.definitions

        private val acceptedFields = definitions.associate { definition ->
            definition.getValue("name").jsonPrimitive.content to definition.getValue("inputSchema").jsonObject
                .getValue("properties").jsonObject.keys
        }
    }
}
