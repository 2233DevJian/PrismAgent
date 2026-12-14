package dev.prism.agent

import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/** Owned by PrismService on its main thread for one user-requested task at a time. */
internal class TaskExecutionPower(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private var activeLock: PowerManager.WakeLock? = null

    fun acquire() {
        if (activeLock != null) return
        try {
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Prism:AgentTask")
            lock.setReferenceCounted(false)
            lock.acquire(30 * 60_000L)
            activeLock = lock
        } catch (e: SecurityException) {
            Log.w("PrismPower", "Task wake lock unavailable", e)
        }
    }

    fun release() {
        val lock = activeLock ?: return
        activeLock = null
        if (lock.isHeld) lock.release()
    }

    companion object {
        fun status(context: Context): String {
            val power = context.getSystemService(PowerManager::class.java)
            val restricted = context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
            val background = if (restricted) "Android 后台限制已开启" else "Android 后台限制未开启"
            val exempt = power.isIgnoringBatteryOptimizations(context.packageName)
            return background + if (exempt) " · 已获电池优化豁免" else " · 未获电池优化豁免"
        }

        fun openSettings(activity: Activity): Boolean {
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null))
            for (intent in listOf(details, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
                try {
                    activity.startActivity(intent)
                    return true
                } catch (_: ActivityNotFoundException) {
                    // Some system images omit one of the settings screens.
                } catch (_: SecurityException) {
                    // Device policy can block a settings screen.
                }
            }
            return false
        }
    }
}
