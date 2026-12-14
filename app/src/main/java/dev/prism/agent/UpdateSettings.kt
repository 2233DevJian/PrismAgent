package dev.prism.agent

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal data class ReleaseCheck(val label: String, val succeeded: Boolean = false)

internal object UpdateFeed {
    private const val MAX_BYTES = 16 * 1024

    fun endpoint(value: String): URL? = runCatching {
        val uri = URI(value)
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null)
        uri.toURL()
    }.getOrNull()

    fun result(body: String, channel: String, installed: Long): ReleaseCheck {
        val manifest = try { Json.parseToJsonElement(body) as? JsonObject } catch (_: SerializationException) { null }
        val invalid = ReleaseCheck("发布清单无效")
        if (manifest == null) return invalid
        val entry = manifest[channel] ?: return ReleaseCheck("清单缺少此渠道")
        if (entry == JsonNull) return ReleaseCheck("暂无发布", true)
        val release = entry as? JsonObject ?: return invalid
        val code = (release["versionCode"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return invalid
        val name = (release["versionName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (code <= 0 || name.length !in 1..40 || name.any(Char::isISOControl)) return invalid
        val label = when {
            code > installed -> "发现新版 $name"
            code < installed -> "本机构建较新"
            else -> "已是最新"
        }
        return ReleaseCheck(label, true)
    }

    fun fetch(url: URL, channel: String, installed: Long): ReleaseCheck {
        val connection = try { url.openConnection() as HttpsURLConnection }
            catch (_: IOException) { return ReleaseCheck("无法连接更新源") }
        return try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            when (val code = connection.responseCode) {
                200 -> connection.inputStream.use { input ->
                    val bytes = ByteArray(MAX_BYTES + 1)
                    var size = 0
                    while (size < bytes.size) {
                        val count = input.read(bytes, size, bytes.size - size)
                        if (count == -1) break
                        size += count
                    }
                    if (size > MAX_BYTES) ReleaseCheck("发布清单过大")
                    else result(String(bytes, 0, size, Charsets.UTF_8), channel, installed)
                }
                401, 403 -> ReleaseCheck("更新源拒绝访问")
                404 -> ReleaseCheck("找不到更新清单")
                else -> ReleaseCheck("更新源返回 HTTP $code")
            }
        } catch (_: SocketTimeoutException) {
            ReleaseCheck("检查超时")
        } catch (_: IOException) {
            ReleaseCheck("无法连接更新源")
        } finally {
            connection.disconnect()
        }
    }
}

internal class UpdateSettings(context: Context, private val scope: CoroutineScope, private val changed: () -> Unit) {
    private val options = context.getSharedPreferences("prism_updates", Context.MODE_PRIVATE)
    private val source = context.getString(R.string.prism_update_manifest_url).trim()
    private val endpoint = UpdateFeed.endpoint(source)
    private val installed = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    private val checking = mutableSetOf<String>()
    private val channel get() = options.getString("channel", "stable") ?: "stable"
    private val automatic get() = options.getBoolean("automatic", true)

    init {
        // An APK upgrade or feed change invalidates a previous comparison with the installed build.
        if (options.getString("source", null) != source || options.getLong("installed", -1) != installed) {
            val edit = options.edit().putString("source", source).putLong("installed", installed)
            for (track in listOf("stable", "beta")) {
                edit.remove("$track.label").remove("$track.time").remove("$track.success")
            }
            edit.apply()
        }
    }

    private val sourceProblem get() = when {
        source.isEmpty() -> "未配置更新源"
        endpoint == null -> "更新源地址无效"
        else -> null
    }

    fun state() = buildJsonObject {
        put("autoCheck", automatic)
        put("channel", channel)
        put("checking", channel in checking)
        put("status", sourceProblem ?: options.getString("$channel.label", ""))
        put("lastChecked", options.getLong("$channel.time", 0))
    }

    fun setAutomatic(value: Boolean) {
        options.edit().putBoolean("automatic", value).apply()
        changed()
        if (value) check()
    }

    fun setChannel(value: String) {
        if (value != "stable" && value != "beta") return
        options.edit().putString("channel", value).apply()
        changed()
        check()
    }

    /** Foreground checks are throttled per channel. A manual check can always retry a completed request. */
    fun check(manual: Boolean = false): String? {
        val url = endpoint ?: return sourceProblem
        val track = channel
        if (!manual) {
            val elapsed = System.currentTimeMillis() - options.getLong("$track.time", 0)
            val interval = if (options.getBoolean("$track.success", false)) 12 * 60 * 60_000L else 15 * 60_000L
            if (!automatic || elapsed in 0 until interval) return null
        }
        if (!checking.add(track)) return null
        changed()
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) { UpdateFeed.fetch(url, track, installed) }
                options.edit().putString("$track.label", outcome.label).putBoolean("$track.success", outcome.succeeded)
                    .putLong("$track.time", System.currentTimeMillis()).apply()
            } finally {
                checking.remove(track)
                if (scope.isActive) changed()
            }
        }
        return null
    }
}
