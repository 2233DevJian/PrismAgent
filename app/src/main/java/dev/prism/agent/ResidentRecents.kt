package dev.prism.agent

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build

/** Some launchers force-stop the whole package on a card swipe, including foreground services. */
internal object ResidentRecents {
    val xiaomiDevice: Boolean
        get() = listOf(Build.MANUFACTURER, Build.BRAND).any { name ->
            listOf("Xiaomi", "Redmi", "Poco").any { it.equals(name, ignoreCase = true) }
        }
    fun selected(context: Context) = context.getSharedPreferences("prism_service", Context.MODE_PRIVATE).getBoolean("protect_card", xiaomiDevice)

    fun select(context: Context, enabled: Boolean) {
        context.getSharedPreferences("prism_service", Context.MODE_PRIVATE).edit().putBoolean("protect_card", enabled).apply()
        sync(context, PrismService.enabled(context))
    }

    fun shouldFold(context: Context, resident: Boolean): Boolean {
        val notifications = context.getSystemService(NotificationManager::class.java)
        return resident && selected(context) && notifications.areNotificationsEnabled() &&
            (notifications.getNotificationChannel(CHANNEL)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
    }

    fun sync(context: Context, resident: Boolean) {
        val exclude = shouldFold(context, resident)
        val main = ComponentName(context, MainActivity::class.java)
        for (task in context.getSystemService(ActivityManager::class.java).appTasks) {
            try {
                val info = task.taskInfo
                if (info.baseIntent.component != main) continue
                val excluded = info.baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS != 0
                if (excluded != exclude) task.setExcludeFromRecents(exclude)
            } catch (_: IllegalArgumentException) { /* The activity was closed while enumerating tasks. */ }
        }
    }
}
