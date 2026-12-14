package dev.prism.agent.tools

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

internal val mcpVersions = listOf("2025-11-25", "2025-06-18", "2025-03-26")

internal data class HttpReply(val status: Int, val body: String = "")

internal class McpProtocol(private val call: (String, JsonObject) -> JsonObject) {
    private fun response(id: JsonElement, result: JsonElement) = HttpReply(200, buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("result", result)
    }.toString())

    private fun error(id: JsonElement, code: Int, message: String, status: Int = 200) = HttpReply(status, buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }.toString())

    fun handle(body: String): HttpReply {
        val message = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (e: SerializationException) {
            return error(JsonNull, -32700, "Parse error", 400)
        } ?: return error(JsonNull, -32600, "Invalid request", 400)
        if (message["jsonrpc"] != JsonPrimitive("2.0")) return error(JsonNull, -32600, "Invalid request", 400)
        val id = message["id"]
        if (id != null && (id !is JsonPrimitive || (!id.isString && id.longOrNull == null)))
            return error(JsonNull, -32600, "Invalid request ID", 400)
        val method = (message["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (method == null) {
            if (id != null && (("result" in message) xor ("error" in message))) return HttpReply(202)
            return error(id ?: JsonNull, -32600, "Missing method", 400)
        }
        if (id == null) return HttpReply(202)
        val params = when (val value = message["params"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> value
            else -> return error(id, -32602, "Expected an object for params")
        }
        return when (method) {
            "initialize" -> {
                val requested = (params["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return error(id, -32602, "Missing protocolVersion")
                response(id, buildJsonObject {
                    put("protocolVersion", if (requested in mcpVersions) requested else mcpVersions.first())
                    putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
                    putJsonObject("serverInfo") { put("name", "prism-phone"); put("version", "1.0") }
                })
            }
            "ping" -> response(id, JsonObject(emptyMap()))
            "tools/list" -> response(id, buildJsonObject { put("tools", JsonArray(phoneTools)) })
            "tools/call" -> {
                val name = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (name == null || name !in phoneToolNames) return error(id, -32602, "Unknown tool")
                val args = params["arguments"] ?: JsonObject(emptyMap())
                if (args !is JsonObject) return error(id, -32602, "Expected an object for arguments")
                val (blocks, failed) = try {
                    val result = call(name, args)
                    val content = buildJsonArray {
                        if (name in setOf("capture_screen", "preview_pdf_page", "preview_image") ||
                            (name == "read_screen" && "data" in result)) {
                            val data = result.getValue("data")
                            val mime = result.getValue("mimeType")
                            addJsonObject { put("type", "text"); put("text", JsonObject(result - "data").toString()) }
                            addJsonObject { put("type", "image"); put("mimeType", mime); put("data", data) }
                        } else addJsonObject { put("type", "text"); put("text", result.toString()) }
                    }
                    content to false
                } catch (e: HumanActionRequired) {
                    textContent(buildJsonObject {
                        put("status", "human_action_required"); put("reason", e.message.orEmpty())
                    }.toString()) to true
                } catch (e: ToolProblem) {
                    textContent(e.message.orEmpty()) to true
                } catch (e: SecurityException) {
                    textContent("Android 拒绝访问，请检查 Prism 的授权并重试。") to true
                } catch (e: Exception) {
                    textContent("手机工具执行失败（${e.javaClass.simpleName}）。请检查当前状态，核对此前操作的结果。") to true
                }
                response(id, buildJsonObject {
                    put("isError", failed)
                    put("content", blocks)
                })
            }
            else -> error(id, -32601, "Method not found")
        }
    }
}

private fun textContent(value: String) = buildJsonArray {
    addJsonObject { put("type", "text"); put("text", value) }
}
