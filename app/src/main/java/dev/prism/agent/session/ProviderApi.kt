package dev.prism.agent.session

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal data class ApiConnection(val baseUrl: String, val protocol: String, val apiKey: String) {
    override fun toString() = "ApiConnection(protocol=$protocol)"
}

internal class ProviderApi(
    val connection: ApiConnection,
    val options: CustomModelOptions = CustomModelOptions(effort = "default"),
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val anthropic = when (connection.protocol) {
        "openai" -> false
        "anthropic" -> true
        else -> throw IllegalArgumentException("不支持的 API 协议。")
    }
    private val base = runCatching { URI(connection.baseUrl.trimEnd('/') + "/") }.getOrNull()
        ?.takeIf {
            !it.host.isNullOrEmpty() && it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null &&
                (it.scheme.equals("https", true) || (it.scheme.equals("http", true) && it.host in setOf("127.0.0.1", "localhost")))
        } ?: throw IllegalArgumentException("请填写有效的 HTTPS API 基地址。")

    init {
        require(connection.apiKey.all { it.code in 33..126 }) { "API 密钥含无效字符。" }
    }

    suspend fun probeModels() {
        request("models").array("data")
    }

    fun effortFor(model: String) = options.effortFor(model, connection.protocol)

    suspend fun models(): List<String> {
        val ids = linkedSetOf<String>()
        val cursors = mutableSetOf<String>()
        var path = "models"
        repeat(30) {
            val page = request(path)
            for (item in page.array("data")) {
                (item as? JsonObject)?.text("id")?.takeIf { it.isNotBlank() }?.let(ids::add)
                if (ids.size == 2000) return ids.toList()
            }
            if (!anthropic || page["has_more"] != JsonPrimitive(true)) return ids.toList()
            val cursor = page.requiredText("last_id")
            check(cursors.add(cursor)) { "模型列表返回了重复的分页位置。" }
            path = "models?after_id=" + URLEncoder.encode(cursor, "UTF-8")
        }
        return ids.toList()
    }

    suspend fun run(model: String, instructions: String, prompt: String, tools: JsonArray,
                    callTool: (String, JsonObject) -> JsonObject, onText: ReplyOutput,
                    onUsage: (JsonObject) -> Unit): Unit = withContext(Dispatchers.IO) {
        require(model.isNotBlank() && prompt.isNotBlank()) { "请选择模型并输入任务。" }
        val effort = effortFor(model)
        val system = if (effort == "ultra") instructions + ULTRA_INSTRUCTIONS else instructions
        val messages = mutableListOf<JsonObject>()
        if (!anthropic && system.isNotBlank()) messages += message("system", JsonPrimitive(system))
        messages += message("user", JsonPrimitive(prompt))
        val definitions = JsonArray(tools.map {
            val schema = it.jsonObject
            val function = buildJsonObject {
                put("name", schema.getValue("name"))
                schema["description"]?.let { description -> put("description", description) }
                put(if (anthropic) "input_schema" else "parameters", schema.getValue("inputSchema"))
            }
            if (anthropic) function else buildJsonObject { put("type", "function"); put("function", function) }
        })
        val allowed = tools.map { it.jsonObject.requiredText("name") }.toSet()
        val counts = ProviderUsage(anthropic)
        val failed = mutableSetOf<ToolOperation>()
        var reachedControl = false
        var containsImages = false
        var displayed = false
        repeat(128) {
            currentCoroutineContext().ensureActive()
            val body = buildJsonObject {
                put("model", model)
                put("messages", JsonArray(messages))
                if (effort != "default") put("reasoning_effort", if (effort == "ultra") "xhigh" else effort)
                options.topP?.let { put("top_p", it) }
                options.temperature?.let { put("temperature", it) }
                if (anthropic) {
                    if (instructions.isNotBlank()) put("system", instructions)
                    put("max_tokens", options.maxOutputTokens ?: 4096)
                } else if (options.maxOutputTokens != null) {
                    val field = if (base.host.equals("api.openai.com", true)) "max_completion_tokens" else "max_tokens"
                    put(field, options.maxOutputTokens)
                }
                if (definitions.isNotEmpty()) put("tools", definitions)
            }
            val response = request(if (anthropic) "messages" else "chat/completions", body, containsImages)
            val usage = response["usage"] as? JsonObject
            val window = listOf(response, usage).firstNotNullOfOrNull { source ->
                ((source?.get("modelContextWindow") ?: source?.get("model_context_window")) as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
            }
            val report = usage?.let(counts::record)
            if (report != null || window != null) onUsage(buildJsonObject {
                report?.forEach { (key, value) -> put(key, value) }
                window?.let { put("modelContextWindow", it) }
            })
            val turn = if (anthropic) claudeTurn(response) else chatTurn(response)
            for (part in turn.textBlocks) {
                if (displayed) onText.newMessage(part) else onText(part)
                displayed = true
            }
            if (turn.calls.isEmpty()) {
                if (failed.isNotEmpty()) throw UnresolvedPhoneCalls(failed.map { it.name }.toSet())
                check(reachedControl || turn.textBlocks.isNotEmpty()) { "模型结束了回复，但没有返回可显示的文字。" }
                return@withContext
            }
            check(turn.calls.map { it.id }.distinct().size == turn.calls.size) { "模型返回了重复的工具调用编号。" }
            messages += turn.assistant
            val results = mutableListOf<JsonObject>()
            val images = mutableListOf<JsonObject>()
            for (call in turn.calls) {
                currentCoroutineContext().ensureActive()
                val result = when {
                    call.name !in allowed -> toolFailure("本次任务未提供该工具。")
                    call.args == null -> toolFailure("工具参数需要是有效的 JSON 对象。")
                    else -> runInterruptible { callTool(call.name, call.args) }
                }
                val blocks = result.array("content").map { it.jsonObject }
                val hasImage = blocks.any { it["type"] == JsonPrimitive("image") }
                containsImages = containsImages || hasImage
                val error = result["isError"] == JsonPrimitive(true)
                val operation = ToolOperation.of(buildJsonObject {
                    put("id", call.id)
                    put("server", "prism")
                    put("tool", call.name)
                    call.args?.let { put("arguments", it) }
                })
                if (error) failed.add(operation)
                else {
                    failed.remove(operation)
                    if (call.name in dev.prism.agent.tools.controlTools) reachedControl = true
                }
                if (anthropic) {
                    results += buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", call.id)
                        put("is_error", error)
                        if (blocks.isNotEmpty()) put("content", JsonArray(blocks.map { providerBlock(it, true) }))
                    }
                } else {
                    val parts = blocks.map { providerBlock(it, false) }
                    val directImage = hasImage && base.host.equals("api.deepseek.com", true)
                    results += buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", call.id)
                        val errorLabel = if (error) listOf("工具执行失败。") else emptyList()
                        if (directImage) put("content", JsonArray(errorLabel.map(::textBlock) + parts))
                        else {
                            val text = parts.mapNotNull { it.text("text") }
                            put("content", (errorLabel + text + if (hasImage) listOf("工具图像附于后续消息。") else emptyList()).joinToString("\n"))
                        }
                    }
                    // Standard Chat Completions permits images in user messages, but only text in tool messages.
                    if (hasImage && !directImage) {
                        images += textBlock("以下是工具调用 ${call.id} 返回的图像，供观察使用。")
                        images += parts.filter { it["type"] == JsonPrimitive("image_url") }
                    }
                }
            }
            if (anthropic) messages += message("user", JsonArray(results))
            else {
                messages += results
                if (images.isNotEmpty()) messages += message("user", JsonArray(images))
            }
        }
        throw IOException("本轮已达到工具调用轮数上限，请核对当前进展后继续。")
    }

    /** The callback is detached from blocked DNS/socket reads so the owning job can cancel immediately. */
    private suspend fun request(path: String, body: JsonObject? = null, containsImages: Boolean = false): JsonObject =
        suspendCancellableCoroutine { waiting ->
            val http = openConnection(base.resolve(path).toURL())
            val disconnected = AtomicBoolean()
            fun disconnect() {
                if (disconnected.compareAndSet(false, true)) runCatching { http.disconnect() }
            }
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                try {
                    if (!waiting.isActive) return@dispatch
                    http.instanceFollowRedirects = false
                    http.useCaches = false
                    http.connectTimeout = 20_000
                    http.readTimeout = 180_000
                    http.setRequestProperty("Accept", "application/json")
                    if (anthropic) http.setRequestProperty("anthropic-version", "2023-06-01")
                    if (connection.apiKey.isNotEmpty()) {
                        if (anthropic) http.setRequestProperty("x-api-key", connection.apiKey)
                        else http.setRequestProperty("Authorization", "Bearer " + connection.apiKey)
                    }
                    val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
                    if (bytes != null) {
                        http.requestMethod = "POST"
                        http.doOutput = true
                        http.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        http.setFixedLengthStreamingMode(bytes.size)
                    }
                    if (!waiting.isActive) return@dispatch
                    http.connect()
                    // A cancellation during connection setup is latched by the continuation. Register
                    // after connect so a premature disconnect cannot leave a later socket orphaned.
                    waiting.invokeOnCancellation {
                        Dispatchers.IO.dispatch(EmptyCoroutineContext) { disconnect() }
                    }
                    if (!waiting.isActive) return@dispatch
                    if (bytes != null) http.outputStream.use { it.write(bytes) }
                    val status = http.responseCode
                    if (status !in 200..299) {
                        val reason = when {
                            status in 300..399 -> "请填写最终 API 地址，授权请求不跟随重定向。"
                            status == 401 || status == 403 -> "请检查该服务的密钥与授权。"
                            status == 402 || status == 429 -> "请检查 API 额度或稍后重试。"
                            status == 404 -> "请检查 API 基地址和模型名称。"
                            containsImages && status in listOf(400, 413, 415, 422) -> "服务拒绝了含图像的请求，请检查模型的视觉能力和输入大小。"
                            status == 400 || status == 422 -> "请检查模型 ID、工具调用能力及接口协议。" +
                                if (body != null && (options.temperature != null || options.topP != null || options.maxOutputTokens != null))
                                    "请确认模型支持所设的采样参数和输出上限。" else ""
                            else -> "请检查服务状态。"
                        }
                        val effortHint = if ((status == 400 || status == 422) && body?.containsKey("reasoning_effort") == true)
                            "若接口不支持当前推理档位，请更换档位或在模型设置中关闭推理深度调节。" else ""
                        throw IOException("API 返回 HTTP $status。$reason$effortHint")
                    }
                    val result = http.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buffer = CharArray(8192)
                        val text = StringBuilder()
                        while (true) {
                            val n = reader.read(buffer)
                            if (n < 0) break
                            if (text.length + n > 8 * 1024 * 1024) throw IOException("API 返回内容过大。")
                            text.append(buffer, 0, n)
                        }
                        try { Json.parseToJsonElement(text.toString()) as? JsonObject }
                        catch (_: IllegalArgumentException) { null }
                    } ?: throw IOException("API 返回的内容不是有效的 JSON 对象。")
                    waiting.resume(result)
                } catch (e: Throwable) {
                    if (waiting.isActive) waiting.resumeWithException(e)
                } finally {
                    disconnect()
                }
            }
        }
}

private data class ApiToolCall(val id: String, val name: String, val args: JsonObject?)
private data class ApiTurn(val assistant: JsonObject, val textBlocks: List<String>, val calls: List<ApiToolCall>)

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.requiredText(key: String) = text(key)?.takeIf { it.isNotBlank() }
    ?: throw IOException("API 返回的数据缺少 $key。")
private fun JsonObject.array(key: String) = get(key) as? JsonArray ?: throw IOException("API 返回的数据缺少 $key 列表。")
private fun message(role: String, content: JsonElement) = buildJsonObject { put("role", role); put("content", content) }
private fun textBlock(text: String) = buildJsonObject { put("type", "text"); put("text", text) }
private fun toolFailure(message: String) = buildJsonObject {
    put("isError", true)
    put("content", JsonArray(listOf(textBlock(message))))
}

private fun claudeTurn(response: JsonObject): ApiTurn {
    val blocks = response.array("content")
    val text = blocks.mapNotNull { it.jsonObject.takeIf { b -> b.text("type") == "text" }?.text("text")?.takeIf(String::isNotBlank) }
    val calls = blocks.mapNotNull {
        val b = it.jsonObject
        if (b.text("type") == "tool_use") ApiToolCall(b.requiredText("id"), b.requiredText("name"), b["input"] as? JsonObject) else null
    }
    when (response.text("stop_reason")) {
        "tool_use" -> check(calls.isNotEmpty()) { "模型请求执行工具，却没有提供调用。" }
        "end_turn", "stop_sequence" -> check(calls.isEmpty()) { "模型的结束状态与工具调用不一致。" }
        "max_tokens", "model_context_window_exceeded" -> throw IOException("模型达到输出或上下文上限，回复未完成。")
        "refusal" -> throw IOException("模型拒绝了当前请求。")
        else -> throw IOException("模型未确认当前回复已完成。")
    }
    return ApiTurn(message("assistant", blocks), text, calls)
}

private fun chatTurn(response: JsonObject): ApiTurn {
    val choice = response.array("choices").firstOrNull() as? JsonObject ?: throw IOException("模型未返回回答。")
    val answer = choice["message"] as? JsonObject ?: throw IOException("模型未返回消息。")
    val calls = (answer["tool_calls"] as? JsonArray).orEmpty().map {
        val call = it.jsonObject
        check(call.text("type") == "function") { "模型请求了不支持的工具类型。" }
        val function = call.getValue("function").jsonObject
        val args = function.text("arguments")?.let { input ->
            try { Json.parseToJsonElement(input) as? JsonObject } catch (_: IllegalArgumentException) { null }
        }
        ApiToolCall(call.requiredText("id"), function.requiredText("name"), args)
    }
    when (choice.text("finish_reason")) {
        "tool_calls" -> check(calls.isNotEmpty()) { "模型请求执行工具，却没有提供调用。" }
        "stop" -> check(calls.isEmpty()) { "模型的结束状态与工具调用不一致。" }
        "length" -> throw IOException("模型达到输出或上下文上限，回复未完成。")
        "content_filter" -> throw IOException("服务的内容过滤器中止了回复。")
        else -> throw IOException("模型未确认当前回复已完成。")
    }
    val assistant = buildJsonObject {
        put("role", "assistant")
        put("content", answer["content"] ?: JsonNull)
        for (key in listOf("tool_calls", "reasoning_content")) answer[key]?.let { put(key, it) }
    }
    val text = answer.text("content") ?: answer.text("refusal")
    return ApiTurn(assistant, listOfNotNull(text?.takeIf(String::isNotBlank)), calls)
}

private fun providerBlock(block: JsonObject, anthropic: Boolean): JsonObject = when (block.text("type")) {
    "text" -> textBlock(block.text("text").orEmpty())
    "image" -> {
        val mime = block.requiredText("mimeType")
        require(mime in setOf("image/png", "image/jpeg", "image/gif", "image/webp")) { "模型接口不支持工具返回的图像格式。" }
        val data = block.requiredText("data")
        buildJsonObject {
            if (anthropic) {
                put("type", "image")
                putJsonObject("source") { put("type", "base64"); put("media_type", mime); put("data", data) }
            } else {
                put("type", "image_url")
                putJsonObject("image_url") { put("url", "data:$mime;base64,$data") }
            }
        }
    }
    else -> throw IOException("模型接口不支持工具返回的内容类型。")
}

private class ProviderUsage(private val anthropic: Boolean) {
    private val total = mutableMapOf<String, Long>()
    private fun JsonObject.count(key: String) =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }

    fun record(usage: JsonObject): JsonObject? {
        val last = buildJsonObject {
            val cached = if (anthropic) usage.count("cache_read_input_tokens") else
                (usage["prompt_tokens_details"] as? JsonObject)?.count("cached_tokens") ?: usage.count("prompt_cache_hit_tokens")
            val input = if (anthropic) usage.count("input_tokens")?.let { it + (cached ?: 0) + (usage.count("cache_creation_input_tokens") ?: 0) }
                else usage.count("prompt_tokens")
            val output = usage.count(if (anthropic) "output_tokens" else "completion_tokens")
            val tokens = usage.count("total_tokens") ?: if (input != null && output != null) input + output else null
            input?.let { put("inputTokens", it) }
            cached?.let { put("cachedInputTokens", it) }
            output?.let { put("outputTokens", it) }
            tokens?.let { put("totalTokens", it) }
            (usage["completion_tokens_details"] as? JsonObject)?.count("reasoning_tokens")?.let { put("reasoningOutputTokens", it) }
        }
        if (last.isEmpty()) return null
        for ((key, value) in last) total[key] = (total[key] ?: 0L) + value.jsonPrimitive.long
        return buildJsonObject {
            put("last", last)
            putJsonObject("total") { for ((key, count) in total) put(key, count) }
        }
    }
}
