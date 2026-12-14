package dev.prism.agent.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal fun recentLocationAge(elapsedNowNanos: Long, fixElapsedNanos: Long): Long? {
    if (fixElapsedNanos <= 0 || fixElapsedNanos > elapsedNowNanos) return null
    return ((elapsedNowNanos - fixElapsedNanos) / 1_000_000L).takeIf { it <= 120_000L }
}

internal fun readCurrentLocation(context: Context, stillForeground: () -> Boolean): JsonObject {
    check(Looper.myLooper() != Looper.getMainLooper()) { "Location requests require the MCP worker." }
    return runBlocking(Dispatchers.Main.immediate) {
        fun requireActive() {
            ForegroundAppService.requireUnlocked(context)
            if (!stillForeground()) throw ToolProblem("请在正在执行的任务中将 Prism 保持在前台并获得焦点，再获取一次定位。")
        }
        requireActive()
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            throw ToolProblem("请在 Prism 中授予使用期间位置权限，允许大致位置即可。")
        val manager = context.getSystemService(LocationManager::class.java)
        if (!manager.isLocationEnabled) throw ToolProblem("手机系统定位已关闭。")
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }.filter { it in manager.allProviders && manager.isProviderEnabled(it) }
        if (candidates.isEmpty()) throw ToolProblem("没有适用于当前权限的已启用定位服务。")
        val answer = withTimeoutOrNull(24_000L) {
            coroutineScope {
                val work = async {
                    for ((index, provider) in candidates.withIndex()) {
                        val share = if (index == candidates.lastIndex) 24_000L else 24_000L / candidates.size
                        val fix = try {
                            withTimeoutOrNull(share) { oneFix(manager, provider, context) }
                        } catch (_: IllegalArgumentException) { null } // Provider removed while the request was starting.
                        if (fix == null) continue
                        val age = recentLocationAge(SystemClock.elapsedRealtimeNanos(), fix.elapsedRealtimeNanos) ?: continue
                        if (!fix.latitude.isFinite() || !fix.longitude.isFinite() ||
                            fix.latitude !in -90.0..90.0 || fix.longitude !in -180.0..180.0) continue
                        requireActive()
                        return@async buildJsonObject {
                            put("latitude", fix.latitude); put("longitude", fix.longitude)
                            put("observedAt", Instant.ofEpochMilli(fix.time).toString()); put("ageMillis", age)
                            put("provider", fix.provider ?: provider); put("permission", if (fine) "fine" else "coarse")
                            if (fix.hasAccuracy() && fix.accuracy.isFinite()) put("horizontalAccuracyMeters", fix.accuracy)
                            else put("horizontalAccuracyMeters", JsonNull)
                        }
                    }
                    null
                }
                try {
                    while (!work.isCompleted) { delay(150L); requireActive() }
                    work.await()
                } finally { work.cancel() }
            }
        }
        answer ?: throw ToolProblem("系统未在 24 秒内返回近期定位。可移到开阔处，或检查系统定位设置。")
    }
}

private suspend fun oneFix(manager: LocationManager, provider: String, context: Context): Location? =
    suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        try {
            manager.getCurrentLocation(provider, cancellation, context.mainExecutor) { fix ->
                if (continuation.isActive) continuation.resume(fix)
            }
        } catch (_: SecurityException) {
            cancellation.cancel()
            if (continuation.isActive) continuation.resumeWithException(
                ToolProblem("Android 拒绝了此次定位请求。请核对 Prism 的使用期间位置权限，回到前台再试。")
            )
        }
    }
