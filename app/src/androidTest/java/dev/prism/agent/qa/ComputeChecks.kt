package dev.prism.agent.qa

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.prism.agent.tools.ComputeTools
import dev.prism.agent.tools.FileTools
import dev.prism.agent.tools.TaskChart
import dev.prism.agent.tools.ToolProblem
import kotlinx.serialization.json.*

/** Exercise the actual renderer and isolated engine with in-memory fixtures only. */
internal fun verifyCompute(app: Context): String {
    for (style in listOf("line", "bar", "scatter")) {
        val data = if (style == "scatter") """"points":[{"x":0,"y":4}]""" else """"values":[4]"""
        val chart = TaskChart.parse(Json.parseToJsonElement(
            """{"name":"本地计算","style":"$style","series":[{"name":"组 A","color":"#2153DE",$data}]}"""
        ).jsonObject)
        val bytes = chart.png()
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            val row = IntArray(image.width)
            image.getPixels(row, 0, image.width, 0, 505, image.width, 1)
            check(Color.parseColor("#2153DE") in row) { "$style data is missing in PNG" }
        } finally { image.recycle() }
    }

    ComputeTools(app, FileTools(app)).use { tools ->
        var stage = 0
        fun run(code: String): JsonObject {
            stage++
            return try { tools.call("eval_javascript", buildJsonObject { put("code",code) }, "compute-check") }
            catch (e: ToolProblem) { throw ToolProblem("JavaScript check $stage failed: ${e.message}") }
        }
        val result = run("globalThis.example = 23; console.info('测试', 4); [2, 3, 5].reduce((a,b) => a+b)")
        check(result["result"] == JsonPrimitive("10") && result["logs"] == JsonPrimitive("测试 4"))
        check(run("['example','fetch','require','document'].every(key=>!(key in globalThis))")["result"] == JsonPrimitive("true"))
        val timeout = runCatching { run("while(true){}") }.exceptionOrNull()
        check(timeout is ToolProblem && timeout.message.orEmpty().contains("执行超时"))
        check(run("12")["result"] == JsonPrimitive("12"))
    }
    return "PNG line, bar and scatter decoded. JavaScript returned results and logs, isolated globals and recovered from timeout."
}
