package dev.prism.agent

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.View

/** Short, renewable foreground votes. Android retains control over power and actual display mode. */
internal class MotionRefresh(private val activity: Activity, private val view: View) {
    private var expiresAt = 0L
    private var savedWindowRate = 0f
    private var savedViewRate = 0f
    private val release = object : Runnable {
        override fun run() {
            val remaining = expiresAt - SystemClock.uptimeMillis()
            if (remaining > 0) view.postDelayed(this, remaining) else stop()
        }
    }

    fun interaction() {
        if (expiresAt != 0L) {
            expiresAt = SystemClock.uptimeMillis() + 1_200
            return
        }
        if (!view.hasWindowFocus() || !view.isShown || activity.isInPictureInPictureMode) return
        val display = view.display ?: return
        val current = display.mode
        val hz = display.supportedModes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxOfOrNull { it.refreshRate } ?: return
        if (hz < 65f) return
        val attributes = activity.window.attributes
        savedWindowRate = attributes.preferredRefreshRate
        if (savedWindowRate != hz) {
            attributes.preferredRefreshRate = hz
            activity.window.attributes = attributes
        }
        if (Build.VERSION.SDK_INT >= 35) {
            savedViewRate = view.requestedFrameRate
            view.requestedFrameRate = hz
        }
        expiresAt = SystemClock.uptimeMillis() + 1_200
        view.postDelayed(release, 1_200)
    }

    fun stop() {
        if (expiresAt == 0L) return
        expiresAt = 0
        view.removeCallbacks(release)
        if (Build.VERSION.SDK_INT >= 35) view.requestedFrameRate = savedViewRate
        val attributes = activity.window.attributes
        if (attributes.preferredRefreshRate != savedWindowRate) {
            attributes.preferredRefreshRate = savedWindowRate
            activity.window.attributes = attributes
        }
    }
}
