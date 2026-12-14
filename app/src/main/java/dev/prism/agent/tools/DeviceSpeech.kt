package dev.prism.agent.tools

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.IllformedLocaleException
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Keep punctuation with its sentence and never split a UTF-16 surrogate pair. */
internal fun speechChunks(text: String, limit: Int): List<String> {
    require(limit >= 2)
    return buildList {
        var start = 0
        while (start < text.length) {
            var end = minOf(start + limit, text.length)
            if (end < text.length) {
                val boundary = text.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?', '\n'), end - 1)
                if (boundary >= start + limit / 2) end = boundary + 1
                else if (text[end - 1].isHighSurrogate()) end--
            }
            val chunk = text.substring(start, end)
            if (chunk.isNotBlank()) add(chunk)
            start = end
        }
    }
}

/** A completed task may leave speech playing. Serialize starts, stops and engine callbacks on main. */
internal object DeviceSpeech {
    private val handler = Handler(Looper.getMainLooper())
    private var active: TextToSpeech? = null
    private var state = "idle"

    private fun snapshot() = buildJsonObject { put("status", state) }
    fun status(): JsonObject = runBlocking(Dispatchers.Main.immediate) { snapshot() }

    private fun release(engine: TextToSpeech, result: String) {
        if (active !== engine) return
        active = null
        state = result
        handler.removeCallbacksAndMessages(engine)
        engine.shutdown()
    }

    fun stop(checkActive: () -> Unit): JsonObject = runBlocking(Dispatchers.Main.immediate) {
        checkActive()
        active?.let { engine ->
            if (state != "starting" && engine.stop() != TextToSpeech.SUCCESS)
                throw ToolProblem("语音引擎未确认停止，请检查手机播放状态。")
            release(engine, "stopped")
        }
        snapshot()
    }

    fun speak(context: Context, text: String, language: String?, checkActive: () -> Unit): JsonObject {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Speech initialization requires a worker." }
        val locale = language?.let {
            try { Locale.Builder().setLanguageTag(it).build() }
            catch (_: IllformedLocaleException) { throw ToolProblem("请填写有效的语言，例如 zh-CN。") }
        }
        val chunks = speechChunks(text, TextToSpeech.getMaxSpeechInputLength() - 1)
        return runBlocking(Dispatchers.Main.immediate) {
            checkActive()
            if (active != null) throw ToolProblem("已有朗读在进行。请等待播放结束，或先使用 stop_speech。")
            val ready = CompletableDeferred<Int>()
            val engine = TextToSpeech(context.applicationContext) { ready.complete(it) }
            active = engine
            state = "starting"
            try {
                val initialized = withTimeoutOrNull(8_000L) { ready.await() }
                if (active !== engine) throw ToolProblem("本次朗读已取消。")
                if (initialized != TextToSpeech.SUCCESS) throw ToolProblem("系统语音引擎未就绪，请检查手机的文字转语音设置。")
                if (locale != null && engine.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE)
                    throw ToolProblem("当前语音引擎不支持该语言，或缺少语音包。")
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        handler.post { if (active === engine) state = "speaking" }
                    }
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == chunks.lastIndex.toString()) handler.post { release(engine, "completed") }
                    }
                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun onError(utteranceId: String?) { handler.post { release(engine, "error") } }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        handler.post { release(engine, "stopped") }
                    }
                })
                checkActive()
                chunks.forEachIndexed { index, chunk ->
                    if (engine.speak(chunk, TextToSpeech.QUEUE_ADD, null, index.toString()) != TextToSpeech.SUCCESS)
                        throw ToolProblem("系统未能接受全部朗读内容。")
                }
                state = "queued"
                // Reclaim a broken engine connection if it never reports completion.
                handler.postDelayed({ release(engine, "error") }, engine, 2 * 60 * 60 * 1000L)
                snapshot()
            } catch (e: Exception) {
                release(engine, "error")
                throw e
            }
        }
    }
}
