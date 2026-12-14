package dev.prism.agent

import android.content.Context
import android.content.SharedPreferences
import dev.prism.agent.session.ProviderModel
import dev.prism.agent.session.ProviderSettings
import kotlinx.serialization.json.*

internal const val DEFAULT_AGENT = "prism"
internal const val GLOBAL_FOLDERS = "global"

/** The system holds grants for the entire app, while Prism assigns each grant a narrower audience. */
internal class FolderScopes(private val existing: Set<String>, assigned: Map<String, Set<String>>) {
    // A missing Prism list meant implicit access in older versions. An empty list meant revoked.
    val legacyPrism = if (DEFAULT_AGENT in assigned) null else existing - assigned.values.flatten().toSet()
    private val scopes = if (legacyPrism == null) assigned else assigned + (DEFAULT_AGENT to legacyPrism)

    fun owners(folder: String) = if (folder in existing) scopes.filterValues { folder in it }.keys else emptySet()

    fun accessibleTo(agent: String): Set<String> {
        if (agent == GLOBAL_FOLDERS || agent !in scopes) return emptySet()
        return existing.intersect(scopes.getValue(agent) + scopes[GLOBAL_FOLDERS].orEmpty())
    }
}

/** Slot IDs never depend on a display name, model ID, or the currently visible conversation. */
internal class AgentProfiles(context: Context) {
    private val prefs = context.getSharedPreferences("prism_agent_profiles", Context.MODE_PRIVATE)
    private val count get() = prefs.getInt("count", 1).coerceIn(1, 5)
    private fun idAt(index: Int) = if (index == 0) DEFAULT_AGENT else "agent-${index + 1}"
    fun contains(id: String) = (0 until count).any { idAt(it) == id }
    val selectedId get() = prefs.getString("selected", DEFAULT_AGENT)?.takeIf(::contains) ?: DEFAULT_AGENT

    fun model(id: String, default: ProviderModel): ProviderModel {
        val state = prefs.all
        val model = state["$id.model"] as? String ?: return default
        return ProviderModel(state["$id.provider"] as? String ?: default.provider, model).selection()
    }

    private val folderScopes get() = listOf(GLOBAL_FOLDERS) + List(count, ::idAt)
    private fun folderIds(scope: String) = prefs.getStringSet("$scope.folders", emptySet()).orEmpty()

    fun folderAssignments(existing: Set<String>): FolderScopes {
        val assigned = folderScopes.filter { it != DEFAULT_AGENT || prefs.contains("$it.folders") }.associateWith(::folderIds)
        val scopes = FolderScopes(existing, assigned)
        // Freeze the implicit default before taking any new SAF permission.
        scopes.legacyPrism?.let { save(prefs.edit().putStringSet("$DEFAULT_AGENT.folders", it)) }
        return scopes
    }

    fun setFolderOwners(folder: String, owners: Set<String>) {
        require(owners.all { it == GLOBAL_FOLDERS || contains(it) }) { "目标智能体不存在。" }
        val edit = prefs.edit()
        for (scope in folderScopes) {
            val old = folderIds(scope)
            if ((scope in owners) != (folder in old))
                edit.putStringSet("$scope.folders", if (scope in owners) old + folder else old - folder)
        }
        save(edit)
    }

    fun describe(default: ProviderModel): JsonObject = buildJsonObject {
        put("selectedId", selectedId)
        putJsonArray("items") {
            repeat(count) { index ->
                val id = idAt(index)
                addJsonObject {
                    put("id", id)
                    put("name", prefs.getString("$id.name", if (index == 0) "Prism" else "智能体 ${index + 1}"))
                    put("avatarTone", prefs.getInt("$id.tone", index % 4))
                    put("useAvatar", prefs.getBoolean("$id.avatar", true))
                    val choice = model(id, default)
                    put("provider", choice.provider); put("model", choice.model)
                }
            }
        }
    }

    fun change(data: JsonObject, providers: ProviderSettings) {
        val id = data.str("profileId")
        require(contains(id)) { "智能体配置已变化，请重新选择。" }
        val edit = prefs.edit()
        when (data.str("op")) {
            "select" -> edit.putString("selected", id)
            "add" -> {
                require(count < 5 && id == selectedId) { "请重新核对智能体槽位。" }
                val next = idAt(count)
                val choice = providers.selected()
                edit.putInt("count", count + 1).putString("selected", next)
                    .putString("$next.provider", choice.provider).putString("$next.model", choice.model)
            }
            "name" -> {
                val value = data.str("value")
                require(value.length <= 24) { "名称最多 24 个字符。" }
                edit.putString("$id.name", value).apply()
                return
            }
            "tone" -> {
                val tone = (data["value"] as? JsonPrimitive)?.intOrNull
                require(tone != null && tone in 0..3) { "无效的头像样式。" }
                edit.putInt("$id.tone", tone)
            }
            "avatar" -> edit.putBoolean("$id.avatar", (data["value"] as? JsonPrimitive)?.booleanOrNull
                ?: throw IllegalArgumentException("无效的头像设置。"))
            "model" -> {
                val provider = data.str("provider")
                val model = ProviderModel(provider, data.str("model")).selection().model
                require(id != DEFAULT_AGENT && model in providers.models(provider)) { "请从提供商的现有模型中选择。" }
                edit.putString("$id.provider", provider).putString("$id.model", model)
            }
            else -> throw IllegalArgumentException("未知智能体设置。")
        }
        save(edit)
    }

    private fun save(edit: SharedPreferences.Editor) {
        check(edit.commit()) { "无法保存智能体配置，请检查存储空间。" }
    }
}
