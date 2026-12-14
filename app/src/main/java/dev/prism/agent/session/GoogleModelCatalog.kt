package dev.prism.agent.session

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

private val googleVariant = Regex("""(gemini-.+)-(low|medium|high|xhigh|max|ultra)$""", RegexOption.IGNORE_CASE)

internal fun googleFamilyId(id: String) = googleVariant.matchEntire(id)?.groupValues?.get(1) ?: id
internal fun googleVariantEffort(id: String) = googleVariant.matchEntire(id)?.groupValues?.get(2)?.lowercase()

internal data class GoogleModelRoute(val model: String, val effort: String, val cliEffort: String?)

/** Family IDs are for selection. Only a model ID advertised by this account may reach --model. */
internal class GoogleModelCatalog(available: List<String>) {
    private val families = available.distinct().groupBy(::googleFamilyId)
    val models get() = families.keys.toList()

    fun variants() = buildJsonObject {
        for ((family, ids) in families) {
            if (ids.size == 1 && ids.single() == family) continue
            putJsonObject(family) {
                for (id in ids) put(if (id == family) "default" else id.substringAfterLast('-').lowercase(), id)
            }
        }
    }

    fun resolve(selection: String, effort: String?): GoogleModelRoute {
        require(effort == null || effort == "default" || effort == "auto" || effort in phoneEfforts) { "未知的推理档位。" }
        val family = googleFamilyId(selection)
        val ids = families[family] ?: error("当前 Google 账号无法使用此模型，请刷新模型列表并重新选择。")
        val base = ids.find { it == family }
        fun route(choice: String): GoogleModelRoute? {
            val level = if (choice == "ultra") "xhigh" else choice
            val variant = ids.find { it != family && it.substringAfterLast('-').equals(level, true) }
            return if (variant != null) GoogleModelRoute(variant, choice, null)
            else base?.let { GoogleModelRoute(it, choice, level) }
        }
        if (effort != null && effort in phoneEfforts)
            return route(effort) ?: error("当前 Google 模型没有所选推理档位，请更改推理强度或更换模型。")
        // Old tasks may carry the actual variant ID even if the preference was automatic.
        googleVariantEffort(selection)?.let { route(it) }?.let { return it }
        return listOf(PHONE_EFFORT, "low", "high", "xhigh", "max").firstNotNullOfOrNull(::route)
            ?: error("当前 Google 模型没有可用的推理档位，请更换模型。")
    }
}
