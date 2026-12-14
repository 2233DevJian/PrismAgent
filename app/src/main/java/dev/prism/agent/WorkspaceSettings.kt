package dev.prism.agent

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.system.Os
import dev.prism.agent.tools.FolderTools
import dev.prism.agent.tools.ForegroundAppService
import dev.prism.agent.tools.PrismNotificationListener
import dev.prism.agent.tools.hasUsageAccess
import kotlinx.serialization.json.*
import java.io.File
import java.util.Properties

/** Public device state for the local control drawer. All permission changes go through Android. */
internal class WorkspaceSettings(private val activity: Activity, private val folders: FolderTools) {
    private val options = activity.getSharedPreferences("prism_service", Context.MODE_PRIVATE)
    private val runtimeVersions = Properties().apply {
        runCatching { activity.assets.open("runtime/versions.properties").use { load(it) } }
    }
    private val kernelRelease = runCatching { Os.uname().release }.getOrNull()
    private fun bundledVersion(key: String, library: String): String? =
        runtimeVersions.getProperty(key)?.takeIf { File(activity.applicationInfo.nativeLibraryDir, library).isFile }
    private val codexVersion = bundledVersion("codex", "libguest_codex.so")
    private val antigravityVersion = bundledVersion("antigravity", "libantigravity_cli.so")
    private fun granted(permission: String) = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val calendar = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    private val details get() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.packageName))

    private fun permission(key: String, name: String, ok: Boolean, state: String = if (ok) "已允许" else "待授权") =
        buildJsonObject { put("key", key); put("name", name); put("granted", ok); put("state", state) }

    fun describe(into: JsonObjectBuilder) = with(into) {
        val notifications = activity.getSystemService(NotificationManager::class.java)
        val system = listOf(
            permission("calendar", "读写系统日历", calendar.all(::granted)),
            permission("alarm", "设置闹钟和计时器", granted(Manifest.permission.SET_ALARM)),
            permission("volume", "调整系统音量", granted(Manifest.permission.MODIFY_AUDIO_SETTINGS)),
            permission("writeSettings", "修改系统设置", Settings.System.canWrite(activity)),
        )
        val count = system.count { it["granted"] == JsonPrimitive(true) }
        val access = ForegroundAppService.accessLabel(activity)
        val grants = try { folders.grants() } catch (e: Exception) {
            put("folderError", e.localizedMessage ?: "暂时无法读取授权目录。")
            null
        }
        if (grants != null) put("folderError", JsonNull)
        val global = grants.orEmpty().filter { GLOBAL_FOLDERS in it.owners }
        put("reduceMotion", options.getBoolean("reduce_motion", false))
        put("assistantInstructions", options.getString("assistant_instructions", "").orEmpty())
        put("launchMode", options.getInt("launch_mode", 0).coerceIn(0, 2))
        val islandAllowed = Settings.canDrawOverlays(activity)
        put("islandAllowed", islandAllowed)
        put("taskIsland", options.getBoolean("task_island", true))
        put("crossAppWindow", options.getBoolean("cross_app_window", ResidentRecents.xiaomiDevice))
        put("foldRecents", ResidentRecents.selected(activity))
        put("batteryStatus", TaskExecutionPower.status(activity))
        val installed = activity.packageManager.getPackageInfo(activity.packageName, 0)
        put("versionName", installed.versionName)
        put("versionCode", installed.longVersionCode)
        put("buildAbi", runtimeVersions.getProperty("abi"))
        put("linuxKernel", kernelRelease)
        put("codexVersion", codexVersion)
        put("antigravityVersion", antigravityVersion)
        put("installedAt", installed.lastUpdateTime)
        put("chatSize", options.getInt("chat_size", 1).coerceIn(0, 2))
        put("systemAccess", JsonArray(system))
        putJsonArray("optionalPerms") {
            add(permission("contacts", "读取联系人", granted(Manifest.permission.READ_CONTACTS)))
            val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
            val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(permission("location", "使用期间的位置", fine || coarse,
                if (fine) "精确位置" else if (coarse) "大致位置" else "待授权"))
            add(permission("listener", "读取系统通知", notifications.isNotificationListenerAccessGranted(
                ComponentName(activity, PrismNotificationListener::class.java))))
            add(permission("usage", "应用使用情况", hasUsageAccess(activity)))
            add(permission("overlay", "任务岛悬浮窗", islandAllowed))
        }
        putJsonArray("permissions") {
            add(permission("a11y", "无障碍屏幕操作", access == "已连接", access))
            add(permission("notif", "后台任务通知", notifications.areNotificationsEnabled()))
            add(permission("system", "系统权限设置", count == system.size, "$count/${system.size} 项已允许"))
            add(permission("folder", "全局授权文件夹", global.isNotEmpty(), when {
                grants == null -> "读取授权异常"; global.isEmpty() -> "可按需添加"; else -> "已选择目录"
            }))
        }
        put("folders", JsonArray(global.map { it.json() }))
        putJsonObject("agentFolders") {
            val byAgent = grants.orEmpty().flatMap { grant ->
                (grant.owners - GLOBAL_FOLDERS).map { it to grant }
            }.groupBy({ it.first }, { it.second.json() })
            for ((id, items) in byAgent) put(id, JsonArray(items))
        }
    }

    fun changeOption(key: String, value: JsonPrimitive?) {
        when (key) {
            "chat_size", "launch_mode" -> value?.intOrNull?.takeIf { it in 0..2 }?.let { options.edit().putInt(key, it).apply() }
            "task_island", "cross_app_window" -> value?.booleanOrNull?.let { options.edit().putBoolean(key, it).apply() }
            "fold_recents" -> value?.booleanOrNull?.let { ResidentRecents.select(activity, it) }
        }
    }

    fun openFolderPicker(requestCode: Int = 8) = activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), requestCode)

    fun openPermission(key: String) {
        fun request(values: Array<String>, code: Int) {
            val missing = values.filterNot(::granted)
            val asked = options.getBoolean("asked_$key", false) ||
                (key == "calendar" && options.getBoolean("system_calendar_blocked", false))
            if (missing.isEmpty() || asked && missing.none(activity::shouldShowRequestPermissionRationale)) {
                activity.startActivity(details)
            } else {
                options.edit().putBoolean("asked_$key", true).apply()
                activity.requestPermissions(values, code)
            }
        }
        when (key) {
            "a11y" -> activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "notif" -> if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
                request(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
            else activity.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
            "calendar" -> request(calendar, 9)
            "alarm", "volume", "details" -> activity.startActivity(details)
            "contacts" -> request(arrayOf(Manifest.permission.READ_CONTACTS), 4)
            "location" -> request(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION), 5)
            "listener" -> activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "overlay" -> try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + activity.packageName)))
            } catch (_: android.content.ActivityNotFoundException) {
                activity.startActivity(details)
            }
            "usage" -> try {
                activity.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:" + activity.packageName)))
            } catch (_: android.content.ActivityNotFoundException) {
                activity.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
            "writeSettings" -> activity.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + activity.packageName)))
        }
    }
}
