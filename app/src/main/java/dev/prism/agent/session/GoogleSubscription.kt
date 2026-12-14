package dev.prism.agent.session

import android.content.Context
import dev.prism.agent.runtime.replaceFile
import dev.prism.agent.runtime.closePipes
import dev.prism.agent.tools.phoneToolNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.Reader
import java.net.URI

/** The official Android CLI owns its OAuth credentials and conversation store in a private HOME. */
class GoogleSubscription(context: Context) {
    private val app = context.applicationContext
    private val home = File(app.noBackupFilesDir, "antigravity")
    private val workspace = File(home, "workspace")
    private val scratch = File(app.cacheDir, "antigravity")

    suspend fun login(onUrl: (String) -> Unit, requestCode: suspend () -> String) {
        withCli(listOf("acp", "--login", "--log-file", "/dev/null"), 600_000) { process ->
            val diagnostics = async { process.errorStream.reader().use { it.readTail() } }
            var requested = false
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val url = googleLoginUrl(line) ?: continue
                    if (requested) continue
                    requested = true
                    onUrl(url)
                    val answer = requestCode().trim()
                    require(answer.length in 1..16_384 && answer.none(Char::isISOControl)) { "Google 授权码无效。" }
                    process.outputStream.bufferedWriter().use { writer -> writer.appendLine(answer) }
                }
            }
            if (process.waitFor() != 0) throw googleFailure(diagnostics.await(), "Google 授权未完成，请重新登录。")
            check(requested) { "Antigravity 未返回 Google 登录地址。" }
        }
    }

    suspend fun models(): List<String> = withCli(listOf("--log-file", "/dev/null", "--output-format", "json", "models"), 60_000) { process ->
        process.outputStream.close()
        val diagnostics = async { process.errorStream.reader().use { it.readTail() } }
        val output = process.inputStream.reader().use { it.readTail(1_048_576) }
        if (process.waitFor() != 0) throw googleFailure(diagnostics.await() + output, "Google 模型列表暂时不可用，请稍后重试。")
        googleModels(output)
    }

    internal suspend fun runTask(
        prompt: String, route: GoogleModelRoute, previousThreadId: String?, mcpUrl: String, bearerToken: String,
        onText: ReplyOutput, onStatus: (String) -> Unit, onThread: (String) -> Unit,
        agentInstructions: String = "",
        onUsage: (JsonObject) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        require(prompt.isNotBlank()) { "任务内容为空。" }
        val mcp = googleMcpConfig(mcpUrl, bearerToken)
        val args = googleRunArguments(route, previousThreadId)
        taskLock.withLock {
            // The platform installer and "agy mcp add" use ~/.gemini/config/mcp_config.json in 1.5.20.
            val config = File(home, ".gemini/config/mcp_config.json")
            val rules = File(workspace, ".agents/rules/prism-task.md")
            replaceFile(config) { it.writeText(mcp.toString()) }
            try {
                replaceFile(rules) { it.writeText(googleSystemRule(route.effort) + agentInstructions) }
                withCli(args, 30 * 60_000L) { process ->
                    val diagnostics = async { process.errorStream.reader().use { it.readTail() } }
                    val input = buildJsonObject {
                        put("event", "user")
                        putJsonObject("message") { put("content", prompt) }
                    }
                    process.outputStream.bufferedWriter().use { it.appendLine(input.toString()) }
                    val stream = GoogleTurn(onText, onStatus, onThread, onUsage)
                    process.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                        stream.acceptLine(line)
                    } }
                    if (process.waitFor() != 0) throw stream.failure
                        ?: googleFailure(diagnostics.await(), "Antigravity 未完成本轮任务。")
                    stream.finish()
                }
            } finally {
                rules.delete()
                config.delete()
            }
        }
    }

    private suspend fun <T : Any> withCli(args: List<String>, timeout: Long, block: suspend CoroutineScope.(Process) -> T): T {
        suspend fun run(): T = withContext(Dispatchers.IO) {
            for (dir in listOf(home, workspace, scratch)) check(dir.isDirectory || dir.mkdirs()) { "无法创建 Google 账号目录。" }
            val binary = File(app.applicationInfo.nativeLibraryDir, "libantigravity_cli.so")
            check(binary.canExecute()) { "此安装缺少 Android ARM64 Antigravity CLI，请安装完整 APK。" }
            val builder = ProcessBuilder(listOf(binary.absolutePath) + args).directory(workspace)
            builder.environment().apply {
                clear()
                put("HOME", home.absolutePath)
                put("TMPDIR", scratch.absolutePath)
                put("PATH", "/system/bin")
                put("SHELL", "/system/bin/sh")
                put("TERM", "dumb")
                put("LANG", "C.UTF-8")
                for (key in listOf("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_TZDATA_ROOT", "ANDROID_RUNTIME_ROOT"))
                    System.getenv(key)?.let { put(key, it) }
            }
            val child = builder.start()
            // The pipe readers can be blocked in Android's native read. Kill the child as soon as the job is cancelled.
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { if (child.isAlive) child.destroyForcibly() } }
            }
            try {
                coroutineScope {
                    try { block(child) } finally { runCatching { if (child.isAlive) child.destroyForcibly() } }
                }
            } finally {
                guard.cancel()
                child.closePipes()
            }
        }
        return withTimeoutOrNull(timeout) { run() }
            ?: error("等待 Google Antigravity 响应超时，请重试。")
    }

    private companion object { val taskLock = Mutex() }
}

private fun Reader.readTail(limit: Int = 8_192): String {
    val text = StringBuilder()
    val buffer = CharArray(4_096)
    while (true) {
        val n = read(buffer)
        if (n < 0) return text.toString()
        text.append(buffer, 0, n)
        if (text.length > limit) text.delete(0, text.length - limit)
    }
}

internal fun googleLoginUrl(line: String): String? {
    val url = line.trim()
    if (!url.startsWith("https://")) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    return url.takeIf { uri.host == "accounts.google.com" && uri.userInfo == null && uri.port == -1 &&
        uri.path.startsWith("/o/oauth2/") }
}

private fun googleObject(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: IllegalArgumentException) { null }

internal fun googleModels(output: String): List<String> {
    val envelope = googleObject(output.trim()) ?: error("Google 模型列表格式异常。")
    check(envelope.value("status") == "SUCCESS") { "Google 模型列表暂时不可用。" }
    val command = envelope["command"] as? JsonObject
    val data = command?.get("data") as? JsonObject
    val items = data?.get("models") as? JsonArray ?: error("Google 未返回账号的模型列表。")
    return items.mapNotNull { (it as? JsonObject)?.value("id")?.takeIf(String::isNotBlank) }.distinct()
}

internal fun googleRunArguments(route: GoogleModelRoute, previousThreadId: String?): List<String> = buildList {
    addAll(listOf("--log-file", "/dev/null", "--settings", googleSettings.toString(),
        "--input-format", "stream-json", "--output-format", "stream-json", "--disable-slash-commands"))
    add("--model=${route.model}")
    route.cliEffort?.let { add("--effort=$it") }
    if (!previousThreadId.isNullOrBlank()) add("--conversation=$previousThreadId")
}

internal const val ULTRA_INSTRUCTIONS =
    "\n\nUltra：遇到可以独立并行的分析、规划或核验工作，主动使用可用的子代理，子代理支持时采用 xhigh 推理。" +
        "主代理协调并核对结果，统一执行手机操作，避免重复写入或发送。简单任务可直接完成。"

internal fun googleSystemRule(effort: String): String = buildString {
    append("---\ntrigger: always_on\n---\n\n")
    append(PHONE_INSTRUCTIONS)
    when (effort) {
        "max" -> append("\n\nMax：本轮由主代理独立推理、核验和交付。")
        "ultra" -> append(ULTRA_INSTRUCTIONS)
    }
}

internal fun googleMcpConfig(url: String, bearer: String): JsonObject {
    val match = requireNotNull(Regex("""http://127\.0\.0\.1:([0-9]{1,5})/mcp""").matchEntire(url))
    require(match.groupValues[1].toInt() in 1..65535 && bearer.isNotBlank() && bearer.none(Char::isISOControl))
    return buildJsonObject {
        putJsonObject("mcpServers") { putJsonObject("prism") {
            put("serverUrl", url)
            putJsonObject("headers") { put("Authorization", "Bearer $bearer") }
            // Lazy MCP tools require the model to read schemas from its HOME. Provide the schemas directly.
            putJsonObject("tools") { phoneToolNames.forEach { name -> putJsonObject(name) { put("eager", true) } } }
        } }
    }
}

internal val googleSettings = buildJsonObject {
    put("agentMode", "")
    put("toolPermission", "request-review")
    put("allowNonWorkspaceAccess", false)
    put("useG1Credits", false)
    putJsonObject("permissions") {
        put("allow", JsonArray(listOf(JsonPrimitive("mcp(prism/*)"))))
        put("deny", JsonArray(listOf("command", "unsandboxed", "read_file", "write_file", "read_url", "execute_url", "download_url")
            .map { JsonPrimitive("$it(*)") }))
    }
}

internal class GoogleSignInRequired : IllegalStateException("请先在 Prism 中登录 Google 个人账号。")

internal fun googleFailure(raw: String, fallback: String): IllegalStateException {
    val text = raw.lowercase()
    return when {
        listOf("please sign in", "authentication required", "authentication failed", "unauthenticated", "invalid_grant", "not signed in").any { it in text } -> GoogleSignInRequired()
        listOf("quota", "rate limit", "resource_exhausted", "429").any { it in text } ->
            IllegalStateException("Google 账号的模型额度或请求频率受限，请稍后重试。")
        "effort" in text && listOf("not support", "unsupported", "not available", "invalid", "no variant", "has no ", "does not", "not adjustable", "not found").any { it in text } ->
            IllegalStateException("当前 Google 模型不支持所选推理强度，请更改推理强度或更换模型。")
        listOf("invalid model", "model selection", "model not found").any { it in text } ->
            IllegalStateException("当前 Google 账号无法使用此模型，请刷新模型列表。")
        listOf("permission_denied", "permission denied", "403").any { it in text } ->
            IllegalStateException("Google 拒绝了本次请求，请核对账号的访问权限。")
        listOf("network", "dial tcp", "connection", "deadline", "certificate", "tls").any { it in text } ->
            IllegalStateException("手机无法连接 Google Antigravity，请检查网络后重试。")
        else -> IllegalStateException(fallback)
    }
}

private fun JsonObject.value(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

internal class GoogleTurn(
    private val onText: ReplyOutput, private val onStatus: (String) -> Unit,
    private val onThread: (String) -> Unit, private val onUsage: (JsonObject) -> Unit,
) {
    private var thread: String? = null
    private var receivedResult = false
    private var malformedEvent = false
    private val streamed = StringBuilder()
    private var responseStep: String? = null
    private var toolSinceText = false
    private val failedTools = mutableSetOf<ToolOperation>()
    var failure: IllegalStateException? = null
        private set

    fun acceptLine(raw: String) {
        val line = raw.trimStart()
        if (line.startsWith("{")) {
            val event = googleObject(line)
            if (event == null) malformedEvent = true else accept(event)
        } else if (line.startsWith("Authentication required", ignoreCase = true)) throw GoogleSignInRequired()
    }

    fun accept(message: JsonObject) {
        val event = message.value("event") ?: return
        val payload = message[event] as? JsonObject ?: return
        val id = payload.value("conversation_id") ?: message.value("conversation_id")
        if (!id.isNullOrBlank() && thread == null) { thread = id; onThread(id) }
        when (event) {
            "step_update" -> when (payload.value("step_type")) {
                "agent_response" -> payload.value("text_delta")?.takeIf(String::isNotEmpty)?.let {
                    val index = payload.value("step_index")
                    if (toolSinceText || (responseStep != null && index != null && index != responseStep)) {
                        streamed.clear()
                        onText.newMessage(it)
                    } else onText(it)
                    toolSinceText = false
                    if (index != null) responseStep = index
                    streamed.append(it)
                }
                "tool" -> {
                    if (streamed.isNotEmpty()) toolSinceText = true
                    toolStep(payload)
                }
            }
            "result" -> {
                receivedResult = true
                (payload["usage"] as? JsonObject)?.let(::googleUsage)?.let(onUsage)
                if (payload.value("status") != "SUCCESS") {
                    failure = googleFailure(payload.value("error").orEmpty(), "Antigravity 未成功完成本轮任务。")
                    return
                }
                val response = payload.value("response").orEmpty()
                when {
                    response.isEmpty() || response == streamed.toString() -> Unit
                    response.startsWith(streamed) -> onText(response.substring(streamed.length))
                    // AGY can include earlier messages in this envelope as well.
                    response.endsWith(streamed) -> Unit
                    else -> onText.newMessage(response)
                }
            }
        }
    }

    fun finish() {
        failure?.let { throw it }
        check(!malformedEvent) { "Antigravity 返回的任务记录不完整，请核对进展后重试。" }
        check(receivedResult) { "Antigravity 连接已中断，未收到本轮结果。" }
        if (failedTools.isNotEmpty()) throw UnresolvedPhoneCalls(failedTools.map { it.name }.toSet())
    }

    private fun toolStep(step: JsonObject) {
        if (step.value("state") == "ACTIVE") {
            onStatus("Antigravity 正在调用工具")
            return
        }
        if (step.value("state") != "DONE") return
        val info = step["tool_info"] as? JsonObject ?: return
        val name = (step.value("tool_name") ?: info.value("name"))?.removePrefix("mcp__prism__")?.removePrefix("mcp_prism_") ?: return
        if (name !in phoneToolNames) return
        val operation = ToolOperation.of(buildJsonObject {
            put("server", "prism")
            put("tool", name)
            info["parameters"]?.let { put("arguments", it) }
        })
        if (info["error"] is JsonObject) {
            failedTools.add(operation)
            onStatus("手机工具调用失败")
        } else {
            failedTools.remove(operation)
            onStatus("手机工具已返回")
        }
    }
}

private fun googleUsage(source: JsonObject): JsonObject? {
    val counts = buildJsonObject {
        for ((key, display) in googleUsageFields) {
            val number = (source[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            if (number != null && number >= 0) put(display, number)
        }
    }
    return if (counts.isEmpty()) null else buildJsonObject { put("last", counts); put("total", counts) }
}

private val googleUsageFields = mapOf("input_tokens" to "inputTokens", "output_tokens" to "outputTokens",
    "total_tokens" to "totalTokens", "cache_read_tokens" to "cachedInputTokens", "thinking_tokens" to "reasoningOutputTokens")
