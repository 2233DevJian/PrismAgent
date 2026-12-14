package dev.prism.agent.session

import kotlinx.serialization.json.*

internal data class CustomModelOptions(
    val displayName: String = "",
    val topP: Double? = null,
    val temperature: Double? = null,
    val contextLimit: Int? = null,
    val maxOutputTokens: Int? = null,
    val effort: String? = null,
) {
    init {
        require(displayName.length <= 48 && displayName.none(Char::isISOControl)) { "模型名称最多为 48 个字符，请移除控制字符。" }
        require(topP == null || topP in 0.0..1.0) { "Top P 应在 0 到 1 之间。" }
        require(temperature == null || temperature in 0.0..2.0) { "温度应在 0 到 2 之间。" }
        require(contextLimit == null || contextLimit in 1..999) { "上下文消息限制应为 0 到 999 的整数。" }
        require(maxOutputTokens == null || maxOutputTokens in 1..1048576) { "最大输出 Token 数应为 1 到 1048576 的整数。" }
        require(effort == null || effort == "default" || effort in phoneEfforts) { "未知的推理档位。" }
    }

    // An absent preference follows model detection. "default" explicitly disables the parameter.
    fun effortFor(model: String, protocol: String): String = when {
        protocol != "openai" -> "default"
        effort != null -> effort
        recognizesReasoning(model) -> PHONE_EFFORT
        else -> "default"
    }

    fun json() = buildJsonObject {
        if (displayName.isNotEmpty()) put("displayName", displayName)
        topP?.let { put("topP", it) }
        temperature?.let { put("temperature", it) }
        contextLimit?.let { put("contextLimit", it) }
        maxOutputTokens?.let { put("maxOutputTokens", it) }
        effort?.let { put("effort", it) }
    }

    companion object {
        private val reasoningGpt = Regex("""^gpt-(?:[5-9]|[1-9]\d+)(?:\.\d+)*(?:-|$)""", RegexOption.IGNORE_CASE)

        fun recognizesReasoning(model: String): Boolean {
            val id = model.substringAfterLast('/')
            return reasoningGpt.containsMatchIn(id) && !id.contains("-chat", ignoreCase = true)
        }

        fun parse(data: JsonObject): CustomModelOptions {
            fun value(key: String): String? {
                val item = data[key] ?: return null
                require(item is JsonPrimitive) { "模型参数格式无效。" }
                return item.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            }
            fun number(key: String) = value(key)?.let { requireNotNull(it.toDoubleOrNull()) { "请输入有效的采样数值。" } }
            fun count(key: String) = value(key)?.let { requireNotNull(it.toIntOrNull()) { "消息条数和 Token 数需要是整数。" } }
            return CustomModelOptions(
                displayName = value("displayName").orEmpty(), topP = number("topP"), temperature = number("temperature"),
                contextLimit = count("contextLimit")?.takeUnless { it == 0 }, maxOutputTokens = count("maxOutputTokens"),
                effort = value("effort"),
            )
        }
    }
}
