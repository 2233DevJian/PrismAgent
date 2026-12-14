package dev.prism.agent.tools

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptSandbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.serialization.json.*
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

internal class ComputeTools(private val app: Context, private val files: FileTools) : AutoCloseable {
    private val sandbox = AtomicReference<JavaScriptSandbox?>()
    @Volatile private var closed = false

    // Revocation can run on the UI thread while a worker is waiting for the service.
    override fun close() {
        closed = true
        sandbox.getAndSet(null)?.let { engine -> Dispatchers.IO.asExecutor().execute { engine.close() } }
    }

    fun call(name: String, args: JsonObject, task: String): JsonObject = when (name) {
        "eval_javascript" -> {
            args.only("code")
            evaluate(args.toolText("code", 32_000))
        }
        "create_chart" -> {
            val filename = DocumentContents.outputName(args.string("name"), "png")
            val chart = TaskChart.parse(args)
            val file = files.saveArtifact(task, filename, "png", "image/png", chart.png())
            buildJsonObject { put("verified", true); put("file", file.json()) }
        }
        else -> throw ToolProblem("未知计算工具。")
    }

    // Rebinding immediately after unbinding can race the teardown of WebView's isolated process.
    // Keep the connection for this attempt, but never share a script's globals or heap.
    @Synchronized private fun evaluate(code: String): JsonObject {
        if (closed) throw ToolProblem("本轮已经结束。")
        try {
            val engine = sandbox.get() ?: connect(app).also(sandbox::set)
            if (closed) {
                sandbox.getAndSet(null)?.close()
                throw ToolProblem("本轮已经结束。")
            }
            val limits = IsolateStartupParameters().apply {
                setMaxHeapSizeBytes(32L * 1024 * 1024)
                setMaxEvaluationReturnSizeBytes(256 * 1024)
            }
            return engine.createIsolate(limits).use { isolate ->
                val text = isolate.evaluateJavaScriptAsync(computationScript(code)).get(5, TimeUnit.SECONDS)
                val output = Json.parseToJsonElement(text).jsonObject
                output["error"]?.let { detail -> throw ToolProblem("JavaScript：${detail.jsonPrimitive.content.take(300)}") }
                output
            }
        } catch (_: TimeoutException) {
            throw ToolProblem("JavaScript 执行超时，请拆分计算或减少循环。")
        } catch (_: ExecutionException) {
            // The OS may reclaim the service or V8 may terminate it on heap exhaustion.
            sandbox.getAndSet(null)?.close()
            throw ToolProblem("JavaScript 沙箱已中断或超出内存、输出限制。")
        } catch (_: IllegalStateException) {
            sandbox.getAndSet(null)?.close()
            throw ToolProblem("JavaScript 沙箱尚未就绪，请稍后重试。")
        }
    }

    companion object {
        val definitions = listOf(
            tool("eval_javascript", "在独立的本机沙箱执行同步 JavaScript 计算。每次清空变量，无网络、文件、DOM 或手机接口。返回最后一个表达式的文本值及 console 日志。", mapOf(
                "code" to schemaField("string", "最多 32000 字符，执行上限 5 秒。示例：const a = [2, 4]; a.reduce((x,y) => x+y)")
            )),
            chartDefinition
        )
    }
}

private fun connect(context: Context): JavaScriptSandbox {
    val unsupported = "系统缺少可限时、限内存的 JavaScript 沙箱，请更新 Android System WebView。"
    if (!JavaScriptSandbox.isSupported()) throw ToolProblem(unsupported)
    val connection = JavaScriptSandbox.createConnectedInstanceAsync(context)
    val engine = try {
        connection.get(5, TimeUnit.SECONDS)
    } catch (error: Exception) {
        // A late binding must still release the app's single sandbox slot.
        connection.addListener({ runCatching { connection.get().close() } }, Dispatchers.IO.asExecutor())
        if (error is TimeoutException) throw ToolProblem("JavaScript 服务连接超时，请稍后重试。")
        throw error
    }
    if (!engine.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION) ||
        !engine.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE) ||
        !engine.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
        engine.close()
        throw ToolProblem(unsupported)
    }
    return engine
}

// Serialization and any user-defined toJSON remain inside the timed, disposable isolate.
internal fun computationScript(code: String) = """
    (() => {
      const json = JSON.stringify, string = String;
      const out = Object.create(null);
      const format = value => typeof value === "object"
        ? json(value, (_, item) => typeof item === "bigint" ? string(item) : item)
        : string(value);
      let logs = "";
      const log = (...args) => {
        if (out.logsTruncated) return;
        const line = (logs ? "\n" : "") + args.map(format).join(" ");
        if (logs.length + line.length > 4000) out.logsTruncated = true;
        logs += line.slice(0, 4000 - logs.length);
      };
      globalThis.console = {log, info:log, warn:log, error:log, debug:log};
      try {
        const value = (0, eval)(${JsonPrimitive(code)});
        if (value && typeof value.then === "function") throw Error("请使用同步表达式");
        const result = value == null ? null : format(value);
        if (result && result.length > 32000) throw Error("结果超出 32000 字符，请分批返回");
        out.result = result ?? null;
        if (logs) out.logs = logs;
      } catch (e) {
        out.error = string(e).slice(0, 300);
      }
      return json(out);
    })()
""".trimIndent()
