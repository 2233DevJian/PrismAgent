package dev.prism.agent

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import dev.prism.agent.skills.BundledSkill
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.skills.skillId
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Local MCP configurations are separate from model accounts. No endpoint is contacted here. */
internal class ExtensionSettings(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val publish: () -> Unit,
    private val send: (JsonObject) -> Unit,
    private val insert: (String) -> Unit,
) {
    private val book = SkillBook(activity.applicationContext)
    private val plugins = activity.getSharedPreferences("prism_mcp_extensions", Activity.MODE_PRIVATE)
    var pickerRequest: String? = null
    var summary: JsonObject = buildJsonObject { put("extensionsReady", false) }
        private set

    fun refresh() = scope.launch { serial.withLock { refreshLocked() } }

    private suspend fun refreshLocked() {
        val next = try {
            withContext(Dispatchers.IO) {
                val skills = book.allSkills
                val items = plugins.all.map { (id, value) ->
                    val saved = Json.parseToJsonElement(value as String).jsonObject
                    buildJsonObject {
                        put("id", id)
                        put("name", saved.str("name"))
                        put("url", validatedEndpoint(saved.str("url")))
                        put("description", saved.str("description"))
                        put("enabled", saved.requiredEnabled())
                    }
                }.sortedWith(compareBy({ it.str("name").lowercase() }, { it.str("id") }))
                buildJsonObject {
                    put("extensionsReady", true)
                    put("skills", skills.count { it.enabled })
                    put("pluginItems", JsonArray(items))
                    putJsonArray("skillItems") {
                        for (skill in skills) addJsonObject {
                            put("name", skill.name)
                            put("description", skill.description)
                            put("builtIn", skill.builtIn)
                            put("enabled", skill.enabled)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            buildJsonObject {
                put("extensionsReady", false)
                put("extensionError", "无法读取本机扩展，请重试。")
            }
        }
        if (next != summary) {
            summary = next
            publish()
        }
    }

    fun handle(data: JsonObject) {
        val id = data.str("requestId")
        val op = data.str("op")
        if (op == "importSkill") {
            if (pickerRequest != null) { reply(id, false, "已有文件选择器打开。"); return }
            pickerRequest = id
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
            try {
                activity.startActivityForResult(pick, PICK_SKILL)
            } catch (_: RuntimeException) {
                pickerRequest = null
                reply(id, false, "无法打开系统文件选择器。")
            }
            return
        }
        if (op == "refresh") { refresh(); return }
        runRequest(id, op) {
            when (op) {
                "savePlugin", "togglePlugin", "deletePlugin" -> changePlugin(op, data)
                "saveSkill" -> {
                    require(skillId.matches(data.str("name"))) { "请填写有效的技能标识。" }
                    val markdown = SkillBook.composeMarkdown(data.str("name"), data.str("description"), data.str("body"))
                    val editingName = data.str("editingName")
                    val expected = data.str("expectedSha256").ifEmpty { null }
                    require(editingName.isEmpty() && expected == null ||
                        editingName == data.str("name") && expected != null) { "请重新打开要编辑的技能。" }
                    book.saveCustom(markdown, expected)
                }
                "toggleSkill" -> book.setEnabled(data.str("name"), data.requiredEnabled())
                "deleteSkill" -> {
                    require(data["confirmed"] == JsonPrimitive(true)) { "请先确认删除。" }
                    book.deleteCustom(data.str("name"))
                }
                "skillDetail", "insertSkill" -> {
                    val skill = book.allSkills.firstOrNull { it.name == data.str("name") }
                        ?: throw IllegalArgumentException("此技能已移除。")
                    if (op == "insertSkill") require(skill.enabled) { "请先启用此技能。" }
                    return@runRequest if (op == "skillDetail") detail(skill) else buildJsonObject { put("name", skill.name) }
                }
                else -> throw IllegalArgumentException("无法识别此扩展操作。")
            }
            null
        }
    }

    fun picked(result: Int, uri: Uri?) {
        val id = pickerRequest.orEmpty()
        pickerRequest = null
        if (result != Activity.RESULT_OK || uri == null) { reply(id, false, "已取消导入。"); return }
        runRequest(id, "importSkill") {
            require(uri.scheme == "content") { "请使用系统文件选择器选择 Markdown 文件。" }
            val resolver = activity.contentResolver
            val filename = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            require(filename != null && filename.endsWith(".md", ignoreCase = true) &&
                filename.none { it == '/' || it == '\\' || it.isISOControl() }) { "请选择 .md 或 SKILL.md 文件。" }
            val bytes = resolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(SkillBook.MAX_MARKDOWN_BYTES + 1)
                var count = 0
                while (count < buffer.size) {
                    val n = input.read(buffer, count, buffer.size - count)
                    if (n < 0) break
                    if (n == 0) throw IOException()
                    count += n
                }
                require(count <= SkillBook.MAX_MARKDOWN_BYTES) { "技能文件不可超过 64 KiB。" }
                ByteBuffer.wrap(buffer, 0, count)
            } ?: throw IOException()
            val markdown = try {
                Charsets.UTF_8.newDecoder().decode(bytes).toString().removePrefix("\uFEFF")
            } catch (_: CharacterCodingException) {
                throw IllegalArgumentException("请使用 UTF-8 编码的 Markdown 文件。")
            }
            book.saveCustom(markdown)
            null
        }
    }

    private fun runRequest(id: String, op: String, work: () -> JsonObject?) {
        scope.launch {
            serial.withLock {
                try {
                    val result = withContext(Dispatchers.IO) { work() }
                    if (op == "insertSkill") insert(requireNotNull(result).str("name"))
                    if (op !in setOf("skillDetail", "insertSkill")) refreshLocked()
                    reply(id, true, when (op) {
                        "savePlugin" -> "已保存 MCP 配置。"
                        "saveSkill" -> "技能已保存。"
                        "importSkill" -> "技能已安装。"
                        "deletePlugin" -> "配置已删除。"
                        "deleteSkill" -> "技能已删除。"
                        else -> ""
                    }, result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    reply(id, false, e.message ?: "请检查填写的内容。")
                } catch (_: Exception) {
                    reply(id, false, "无法读写本机扩展，请重试。")
                }
            }
        }
    }

    private fun reply(id: String, ok: Boolean, message: String, result: JsonObject? = null) = send(buildJsonObject {
        put("requestId", id)
        put("ok", ok)
        put("message", message)
        result?.let { put("result", it) }
    })

    private fun detail(skill: BundledSkill) = buildJsonObject {
        put("name", skill.name)
        put("sha256", skill.sha256)
        put("description", skill.description)
        put("builtIn", skill.builtIn)
        put("enabled", skill.enabled)
        put("body", skill.markdown.substringAfter("\n---\n"))
    }

    private fun changePlugin(op: String, data: JsonObject) {
        val key = data.str("pluginId").ifEmpty {
            require(op == "savePlugin") { "找不到此配置。" }
            UUID.randomUUID().toString()
        }
        val previous = plugins.getString(key, null)?.let { Json.parseToJsonElement(it).jsonObject }
        require(data.str("pluginId").isEmpty() || previous != null) { "此配置已移除。" }
        val change = plugins.edit()
        when (op) {
            "savePlugin" -> {
                val name = data.str("name").trim()
                val description = data.str("description").trim()
                require(name.length in 1..80 && name.none { it.isISOControl() }) { "名称须为 1–80 个字符的单行文本。" }
                require(description.length <= 1024) { "简介不可超过 1024 个字符。" }
                val endpoint = validatedEndpoint(data.str("url"))
                change.putString(key, buildJsonObject {
                    put("id", key)
                    put("name", name)
                    put("url", endpoint)
                    put("description", description)
                    put("enabled", data.requiredEnabled())
                }.toString())
            }
            "togglePlugin" -> change.putString(key, JsonObject(requireNotNull(previous) +
                ("enabled" to JsonPrimitive(data.requiredEnabled()))).toString())
            "deletePlugin" -> {
                require(data["confirmed"] == JsonPrimitive(true)) { "请先确认删除。" }
                change.remove(key)
            }
        }
        if (!change.commit()) {
            val rollback = plugins.edit()
            if (previous == null) rollback.remove(key) else rollback.putString(key, previous.toString())
            rollback.commit()
            throw IOException()
        }
    }

    private fun validatedEndpoint(raw: String): String {
        val address = raw.trim()
        val uri = runCatching { URI(address).parseServerAuthority() }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val loopback = host in setOf("localhost", "[::1]", "[0:0:0:0:0:0:0:1]") ||
            host.split('.').let { octets -> octets.size == 4 && octets.first() == "127" &&
                octets.all { it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() <= 255 } }
        require(address.length <= 2048 && uri != null && host.isNotEmpty() &&
            (uri.scheme.equals("https", true) || loopback && uri.scheme.equals("http", true)) &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            !uri.rawAuthority.endsWith(':') && (uri.port == -1 || uri.port in 1..65535)) {
            "请输入 HTTPS 地址（本机回环地址可用 HTTP），请移除账号、查询参数和片段。"
        }
        return address
    }

    private fun JsonObject.requiredEnabled(): Boolean = (get("enabled") as? JsonPrimitive)?.booleanOrNull
        ?: throw IllegalArgumentException("请选择启用或停用。")

    companion object {
        const val PICK_SKILL = 19
        private val serial = Mutex()
    }
}
