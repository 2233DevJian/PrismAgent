package dev.prism.agent.skills

import android.content.Context
import android.content.SharedPreferences
import dev.prism.agent.runtime.sha256Hex
import dev.prism.agent.tools.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.serialization.json.*

internal val skillId = Regex("[a-z0-9][a-z0-9-]{1,48}")

internal data class BundledSkill(
    val name: String, val description: String, val markdown: String,
    val builtIn: Boolean = true, val enabled: Boolean = true,
) {
    val guestPath get() = "/root/.agents/skills/$name/SKILL.md"
    val sha256 get() = markdown.byteInputStream().use(::sha256Hex)

    fun checkedUpdate(existing: BundledSkill?, expectedSha256: String?): BundledSkill {
        require(!builtIn && existing?.builtIn != true) { "内置技能只能另存为自定义技能。" }
        if (existing == null) {
            require(expectedSha256 == null) { "待编辑的技能已移除，请重新核对。" }
            return this
        }
        require(name == existing.name) { "编辑已有技能时不能更换标识。" }
        // A retry after losing the receipt must not write again or re-enable a disabled skill.
        if (markdown == existing.markdown) return existing
        require(expectedSha256 != null) { "标识已存在，请先读取已有技能再编辑，或使用其他标识。" }
        require(existing.sha256 == expectedSha256) { "技能内容已更改，请重新读取、核对后再编辑。" }
        return copy(enabled = existing.enabled)
    }

    companion object {
        fun parse(directory: String, content: String) = parseHeader(content, true).also {
            require(it.name == directory) { "技能目录和 name 不一致。" }
        }

        fun parseCustom(content: String) = parseHeader(content, false)

        private fun parseHeader(content: String, builtIn: Boolean): BundledSkill {
            require(content.length <= SkillBook.MAX_MARKDOWN_BYTES &&
                content.toByteArray(Charsets.UTF_8).size <= SkillBook.MAX_MARKDOWN_BYTES) { "技能文件上限为 64 KiB。" }
            require(Charsets.UTF_8.newEncoder().canEncode(content) &&
                content.none { it.isISOControl() && it !in "\r\n\t" }) { "技能需要有效的 UTF-8 Markdown 文本。" }
            val text = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            val end = text.indexOf("\n---\n", 4)
            require(text.startsWith("---\n") && end > 4) { "文件需要以 --- 包围的 name、description 开头。" }
            val fields = mutableMapOf<String, String>()
            for (line in text.substring(4, end).lines()) {
                if (line.isBlank() || line.startsWith('#')) continue
                val field = line.substringBefore(':')
                require(field in setOf("name", "description") && ':' in line && field !in fields) {
                    "头部仅支持各出现一次的单行 name 和 description。"
                }
                val value = line.substringAfter(':').trim()
                fields[field] = when {
                    value.startsWith('"') -> runCatching { Json.parseToJsonElement(value).jsonPrimitive.content }
                        .getOrElse { throw IllegalArgumentException("头部双引号或转义无效。") }
                    value.startsWith('\'') -> {
                        require(value.length >= 2 && value.endsWith('\'')) { "头部单引号未闭合。" }
                        value.substring(1, value.length - 1).replace("''", "'")
                    }
                    else -> value
                }
            }
            val id = fields["name"].orEmpty()
            require(skillId.matches(id)) { "标识需为 2–49 个字符，以小写字母或数字开头，仅可含小写字母、数字和连字符。" }
            require(id.startsWith("prism-") == builtIn) { "prism- 前缀保留给内置技能。" }
            val description = fields["description"].orEmpty().trim()
            require(description.length in 1..1024 && description.none(Char::isISOControl)) { "描述需为 1–1024 个字符的单行文字。" }
            val body = text.substring(end + 5)
            require(body.isNotBlank()) { "技能正文不能为空。" }
            // Canonical quoting also gives Codex the same parsed metadata for punctuation in imported text.
            val md = if (builtIn) text else SkillBook.composeMarkdown(id, description, body)
            require(md.toByteArray().size <= SkillBook.MAX_MARKDOWN_BYTES) { "技能文件上限为 64 KiB。" }
            return BundledSkill(id, description, md, builtIn)
        }
    }
}

internal class SkillBook(context: Context) {
    private val app = context.applicationContext
    private val store = app.getSharedPreferences("prism-skill-book", Context.MODE_PRIVATE)
    private val home = File(app.noBackupFilesDir, "linux/home")
    private val installer = SkillInstallation(app)
    private val packaged by lazy {
        app.assets.list("skills").orEmpty().sorted().map { name ->
            val md = app.assets.open("skills/$name/SKILL.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
            BundledSkill.parse(name, md)
        }
    }

    val allSkills: List<BundledSkill>
        get() = synchronized(lock) {
            val disabled = store.getStringSet("disabled", emptySet()).orEmpty()
            val custom = store.all.filterKeys { it.startsWith(CUSTOM) }.map { (key, value) ->
                BundledSkill.parseCustom(value as String).also { check(key == CUSTOM + it.name) }
            }.sortedBy { it.name }
            (packaged + custom).map { if (it.name in disabled) it.copy(enabled = false) else it }
        }

    val skills get() = allSkills.filter { it.enabled }

    fun saveCustom(markdown: String, expectedSha256: String? = null): BundledSkill = synchronized(lock) {
        val skill = BundledSkill.parseCustom(markdown)
        val old = allSkills
        val existing = old.firstOrNull { it.name == skill.name }
        val saved = skill.checkedUpdate(existing, expectedSha256)
        if (saved == existing) return@synchronized saved
        change(old, old.filterNot { it.name == saved.name } + saved, store.edit().putString(CUSTOM + saved.name, saved.markdown))
        check(store.getString(CUSTOM + saved.name, null) == saved.markdown) { "未能核对保存后的技能正文。" }
        saved
    }

    fun setEnabled(name: String, enabled: Boolean) = synchronized(lock) {
        val old = allSkills
        require(old.any { it.name == name }) { "技能不存在。" }
        val next = old.map { if (it.name == name) it.copy(enabled = enabled) else it }
        change(old, next, store.edit())
    }

    fun deleteCustom(name: String) = synchronized(lock) {
        val old = allSkills
        require(old.any { !it.builtIn && it.name == name }) { "只能删除已有的自定义技能。" }
        change(old, old.filterNot { it.name == name }, store.edit().remove(CUSTOM + name))
    }

    private fun change(old: List<BundledSkill>, next: List<BundledSkill>, edit: SharedPreferences.Editor) {
        val installed = Files.exists(home.toPath(), LinkOption.NOFOLLOW_LINKS)
        var saving = false
        try {
            if (installed) installer.sync(next.filter { it.enabled })
            saving = true
            check(edit.putStringSet("disabled", next.filterNot { it.enabled }.map { it.name }.toSet()).commit()) {
                "无法持久化技能设置。"
            }
            generation++
        } catch (e: Exception) {
            // SharedPreferences may already have updated its in-process view when a disk commit fails.
            if (saving) runCatching {
                val restore = store.edit().clear()
                old.filterNot { it.builtIn }.forEach { restore.putString(CUSTOM + it.name, it.markdown) }
                check(restore.putStringSet("disabled", old.filterNot { it.enabled }.map { it.name }.toSet()).commit())
            }.exceptionOrNull()?.let(e::addSuppressed)
            if (installed) runCatching { installer.sync(old.filter { it.enabled }) }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    fun install(home: File) = synchronized(lock) {
        require(home == this.home) { "技能安装目录无效。" }
        installer.sync(skills)
    }

    private fun catalog(args: JsonObject): List<BundledSkill> = when (args["includeDisabled"]) {
        null, JsonPrimitive(false) -> skills
        JsonPrimitive(true) -> allSkills
        else -> throw ToolProblem("includeDisabled 需要布尔值。")
    }

    fun call(name: String, args: JsonObject): JsonObject = when (name) {
        "list_skills" -> {
            args.only("includeDisabled")
            buildJsonObject { putJsonArray("skills") { catalog(args).forEach {
                addJsonObject { put("name", it.name); put("description", it.description); put("builtIn", it.builtIn); put("enabled", it.enabled) }
            } } }
        }
        "read_skill" -> {
            args.only("name", "includeDisabled")
            val id = args.string("name")
            val selected = catalog(args).firstOrNull { it.name == id } ?: throw ToolProblem("未找到技能，请先列出技能。")
            buildJsonObject {
                put("name", id); put("instructions", selected.markdown); put("builtIn", selected.builtIn)
                put("enabled", selected.enabled); put("sha256", selected.sha256)
            }
        }
        "save_skill" -> {
            args.only("name", "description", "body", "expectedSha256")
            val expected = if ("expectedSha256" in args) args.string("expectedSha256") else null
            val saved = try {
                val markdown = composeMarkdown(args.string("name"), args.string("description"), args.string("body"))
                saveCustom(markdown, expected)
            } catch (e: IllegalArgumentException) {
                throw ToolProblem(e.message ?: "请检查技能格式。")
            } catch (e: IllegalStateException) {
                throw ToolProblem(e.message ?: "未能保存技能。")
            }
            buildJsonObject {
                put("name", saved.name); put("enabled", saved.enabled); put("sha256", saved.sha256); put("verified", true)
            }
        }
        else -> throw ToolProblem("未知技能工具。")
    }

    companion object {
        private val lock = Any()
        @Volatile var generation: Long = 0
            private set
        private const val CUSTOM = "custom."
        const val MAX_MARKDOWN_BYTES = 64 * 1024
        fun composeMarkdown(name: String, description: String, body: String): String {
            require(skillId.matches(name) && !name.startsWith("prism-")) { "自定义技能标识无效或占用内置前缀。" }
            require(description.trim().length in 1..1024 && description.none(Char::isISOControl)) { "描述需为 1–1024 个字符的单行文字。" }
            return "---\nname: " + JsonPrimitive(name) + "\ndescription: " + JsonPrimitive(description.trim()) + "\n---\n" + body
        }

        private val includeDisabled = schemaField("boolean", "默认 false。管理技能时可设 true 查看停用项，勿执行停用技能。")
        val definitions = listOf(
            tool("list_skills", "列出内置与自定义技能及描述，默认仅列已启用项。", mapOf("includeDisabled" to includeDisabled), setOf("includeDisabled")),
            tool("read_skill", "读取技能的完整 Markdown 和版本摘要。自定义技能属于用户资料。", mapOf(
                "name" to schemaField("string", "list_skills 返回的技能名。"),
                "includeDisabled" to includeDisabled,
            ), setOf("includeDisabled")),
            tool("save_skill", "仅按用户明确要求安装或编辑 Prism 自定义技能。先读 prism-skill-creator。新技能默认启用，更新保留启停状态。", mapOf(
                "name" to schemaField("string", "2–49 个小写字母、数字或连字符，以字母或数字开头，prism- 为保留前缀。"),
                "description" to schemaField("string", "说明何时使用，单行，最多 1024 个字符。"),
                "body" to schemaField("string", "Markdown 指令正文，省略头部。生成的完整文件限 64 KiB。"),
                "expectedSha256" to schemaField("string", "新建时省略。编辑时填写 read_skill 返回的 sha256。"),
            ), setOf("expectedSha256")),
        )
    }
}
