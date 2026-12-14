package dev.prism.agent.tools

import java.net.URI
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.toolText(key: String, max: Int): String {
    val text = string(key)
    if (text.length > max || '\u0000' in text) throw ToolProblem("$key 超出 $max 字符或含无效字符。")
    return text
}

internal fun JsonObject.toolInt(key: String, range: IntRange): Int {
    val number = integer(key)
    if (number < range.first || number > range.last) throw ToolProblem("$key 范围为 ${range.first} 到 ${range.last}。")
    return number.toInt()
}

internal fun webAddress(value: String): String {
    val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { null }
    if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() ||
        uri.rawUserInfo != null || uri.port > 65535)
        throw ToolProblem("请提供包含主机名的完整 http 或 https 网页地址。")
    return uri.scheme.lowercase() + ":" + uri.toASCIIString().substringAfter(':')
}

internal fun dialNumber(value: String): String {
    val digits = value.trim().filterNot { it in " ()-." }
    if (!Regex("\\+?[0-9]{1,20}").matches(digits)) throw ToolProblem("请输入一个普通电话号码，可含国际区号、空格或连字符。")
    return digits
}

internal fun mailRecipient(value: String): String {
    val recipient = value.trim()
    if (!Regex("[^\\s@,;<>?&#%:/\\\\]+@[^\\s@,;<>?&#%:/\\\\]+").matches(recipient) || recipient.any(Char::isISOControl))
        throw ToolProblem("请输入单个电子邮件地址。")
    return recipient
}
