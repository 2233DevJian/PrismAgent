package dev.prism.agent.qa

import android.app.Instrumentation
import android.view.ContextThemeWrapper
import dev.prism.agent.*
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Exercise the same local assets and WebMessagePort used by the launcher, with isolated task data. */
internal fun verifyChatUi(instrumentation: Instrumentation): String {
    lateinit var home: OpticalHome
    val actions = LinkedBlockingQueue<Pair<String, JsonObject>>()
    fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    fun js(script: String): String {
        val result = CompletableFuture<String>()
        main { home.root.evaluateJavascript(script) { result.complete(it) } }
        return result.get(5, TimeUnit.SECONDS)
    }
    fun expect(action: String): JsonObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (true) {
            val item = actions.poll((end - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                ?: error("No optical UI command $action")
            if (item.first == action) return item.second
        }
    }
    main {
        val ctx = ContextThemeWrapper(instrumentation.targetContext, android.R.style.Theme_Material_Light_NoActionBar)
        home = OpticalHome(ctx) { name, data -> actions.add(name to data) }
        home.render(ScreenState(), null, false)
    }
    try {
        expect("history")
        js("setPrompt('整理文件',true); document.querySelector('#send-btn').click()")
        check(expect("send").str("value") == "整理文件")
        val task = TaskRecord("fixture", "整理文件")
        main { home.render(ScreenState(busy = true, task = task), task, false) }
        fun waitFor(selector: String) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (js("Boolean(document.querySelector(\"$selector\"))") != "true") {
                check(System.nanoTime() < until) { "Missing $selector" }; Thread.sleep(30)
            }
        }
        waitFor("#send-btn.stop")
        js("document.querySelector('#send-btn').click()")
        check(expect("stop").str("id") == task.id)
        val review = task.copy(phase = TaskPhase.REVIEW, note = "请核对文件")
        main { home.render(ScreenState(task = review), review, false) }
        waitFor("[data-command='done']")
        js("document.querySelector('[data-command=done]').click()")
        check(expect("done").str("id") == task.id)
        return "OK: optical assets, native message port, draft, send, stop, review handoff"
    } finally { main { home.dispose() } }
}
