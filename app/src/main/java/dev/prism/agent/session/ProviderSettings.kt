package dev.prism.agent.session

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.json.*
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ProviderModel(val provider: String, val model: String) {
    fun json() = buildJsonObject { put("provider", provider); put("model", model) }
    fun selection() = if (provider == "gemini") copy(model = googleFamilyId(model)) else this
}

internal val providerIds = listOf("chatgpt", "gemini", "claude", "deepseek", "custom")
internal val apiProviderIds = setOf("claude", "deepseek", "custom")
private val defaultModel = ProviderModel("chatgpt", "gpt-6.2-sol")
private val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._/:@+\\-]{0,199}")

internal data class ProviderEndpoint(val baseUrl: String, val protocol: String) {
    val loopback get() = URI(baseUrl).host in setOf("localhost", "127.0.0.1")
    val binding get() = "$protocol|$baseUrl"
    private fun associatedData(id: String): ByteArray = "prism-api-v1\u0000$id\u0000$protocol\u0000$baseUrl".toByteArray()

    fun encrypt(id: String, secret: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(associatedData(id))
        check(cipher.iv.size == 12)
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(secret.toByteArray()))
    }

    fun decrypt(id: String, encoded: String, key: SecretKey): String {
        val combined = Base64.getDecoder().decode(encoded)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, combined.copyOfRange(0, 12)))
        cipher.updateAAD(associatedData(id))
        return cipher.doFinal(combined, 12, combined.size - 12).toString(Charsets.UTF_8)
    }

    companion object {
        fun forProvider(id: String, address: String, protocol: String): ProviderEndpoint = when (id) {
            "claude" -> ProviderEndpoint("https://api.anthropic.com/v1", "anthropic")
            "deepseek" -> ProviderEndpoint("https://api.deepseek.com", "openai")
            "custom" -> {
                require(protocol in setOf("openai", "anthropic")) { "请选择受支持的 API 协议。" }
                val value = address.trim()
                val uri = runCatching { URI(value).parseServerAuthority() }.getOrNull()
                val scheme = uri?.scheme?.lowercase(Locale.ROOT)
                val host = uri?.host?.lowercase(Locale.ROOT)
                val loopbackHttp = scheme == "http" && host in setOf("localhost", "127.0.0.1")
                require(uri != null && (scheme == "https" || loopbackHttp) && !host.isNullOrBlank() &&
                    uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                    !uri.rawAuthority.endsWith(':') && (uri.port == -1 || uri.port in 1..65535) &&
                    value.length <= 2048 && !uri.rawPath.orEmpty().contains('%') &&
                    uri.rawPath.orEmpty().split('/').none { it == "." || it == ".." }) {
                    "请输入 HTTPS 基础地址，手机本机也支持 HTTP localhost 或 127.0.0.1。请勿包含密钥、查询参数或片段。"
                }
                val defaultPort = if (scheme == "https") 443 else 80
                val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
                val path = uri.rawPath.orEmpty().trimEnd('/')
                ProviderEndpoint("$scheme://$host$port$path", protocol)
            }
            else -> throw IllegalArgumentException("该提供商使用官方账号登录。")
        }
    }
}

internal data class ModelDock(
    val slots: List<ProviderModel?> = listOf(defaultModel, null, null),
    val active: Int = 0,
) {
    val selected get() = requireNotNull(slots[active])

    fun set(index: Int, item: ProviderModel?): ModelDock {
        require(index in slots.indices) { "请选择有效的快捷栏位。" }
        require(item == null || slots.indexOf(item) in listOf(-1, index)) { "此模型已在其他快捷栏位中。" }
        val next = slots.toMutableList().apply { this[index] = item }
        val selectedIndex = if (next[active] != null) active else next.indexOfFirst { it != null }
        require(selectedIndex >= 0) { "请至少保留一个快捷模型，可直接替换当前栏位。" }
        return ModelDock(next, selectedIndex)
    }

    fun select(item: ProviderModel): ModelDock {
        val index = slots.indexOf(item)
        require(index >= 0) { "请先把这个模型加入快捷栏位。" }
        return copy(active = index)
    }

    fun move(index: Int, item: ProviderModel): ModelDock {
        require(index in slots.indices) { "请选择有效的目标栏位。" }
        val source = slots.indexOf(item)
        require(source >= 0) { "这个模型已不在快捷栏位中。" }
        if (source == index) return this
        val next = slots.toMutableList()
        next[source] = slots[index]
        next[index] = item
        return copy(slots = next, active = next.indexOf(selected))
    }

    fun withoutProvider(id: String): ModelDock {
        val remaining = slots.map { it?.takeUnless { item -> item.provider == id } }
        val first = remaining.indexOfFirst { it != null }
        if (first < 0) return ModelDock()
        return ModelDock(remaining, if (remaining[active] != null) active else first)
    }

    fun json() = buildJsonObject {
        put("active", active)
        put("slots", JsonArray(slots.map { it?.json() ?: JsonNull }))
    }

    companion object {
        fun read(raw: String?): ModelDock = runCatching {
            val data = Json.parseToJsonElement(requireNotNull(raw)).jsonObject
            val slots = data.getValue("slots").jsonArray.map { element ->
                if (element == JsonNull) null else element.jsonObject.let {
                    val id = it.getValue("provider").jsonPrimitive.content
                    val model = it.getValue("model").jsonPrimitive.content
                    require(id in providerIds && modelId.matches(model))
                    ProviderModel(id, model)
                }
            }
            val active = data.getValue("active").jsonPrimitive.int
            require(slots.size == 3 && active in slots.indices && slots[active] != null &&
                slots.filterNotNull().distinct().size == slots.filterNotNull().size)
            // Older docks could pin two thinking levels of the same Gemini family.
            val normalized = slots.map { it?.selection() }
            val seen = mutableSetOf(normalized[active])
            ModelDock(normalized.mapIndexed { index, item ->
                if (index == active || item == null || seen.add(item)) item else null
            }, active)
        }.getOrElse { ModelDock() }
    }
}

internal class ProviderSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("provider_accounts", Context.MODE_PRIVATE)
    private fun dock() = ModelDock.read(prefs.getString("dock", null))

    fun selected(): ProviderModel = synchronized(lock) { dock().selected }

    fun setSlot(index: Int, provider: String, model: String, select: Boolean = false) = synchronized(lock) {
        val item = ProviderModel(provider, model).selection()
        require(item.model in models(provider)) { "请从提供商的模型列表选择。" }
        val next = dock().set(index, item)
        saveDock(if (select) next.select(item) else next)
    }

    fun clearSlot(index: Int) = synchronized(lock) { saveDock(dock().set(index, null)) }
    fun moveSlot(index: Int, provider: String, model: String) = synchronized(lock) {
        saveDock(dock().move(index, ProviderModel(provider, model).selection()))
    }
    fun select(provider: String, model: String) = synchronized(lock) { saveDock(dock().select(ProviderModel(provider, model).selection())) }
    private fun saveDock(value: ModelDock) = persist(prefs.edit().putString("dock", value.json().toString()))

    private fun list(key: String): List<String> = prefs.getString(key, null)?.let { raw ->
        runCatching { Json.parseToJsonElement(raw).jsonArray.map { it.jsonPrimitive.content }.filter(modelId::matches) }
            .getOrDefault(emptyList())
    }.orEmpty()

    fun models(id: String): List<String> = synchronized(lock) {
        require(id in providerIds) { "未知的模型提供商。" }
        if (id == "gemini") return@synchronized GoogleModelCatalog(list("gemini.catalog")).models
        val catalog = if (id == "chatgpt" && !prefs.contains("$id.catalog")) listOf(defaultModel.model) else list("$id.catalog")
        (list("$id.manual") + catalog).distinct()
    }

    fun removeModel(id: String, model: String) = synchronized(lock) {
        require(id in apiProviderIds && model in models(id)) { "模型列表已变化，请重新选择。" }
        require(ProviderModel(id, model) !in dock().slots) { "请先在快捷栏中替换或移除此模型。" }
        persist(prefs.edit().putString("$id.manual", encode(list("$id.manual") - model))
            .putString("$id.catalog", encode(list("$id.catalog") - model))
            .putLong("$id.revision", revision(id) + 1))
    }

    fun setModels(id: String, models: List<String>): Boolean = synchronized(lock) {
        require(id in providerIds) { "未知的模型提供商。" }
        val valid = models.asSequence().filter(modelId::matches).distinct().take(2000).toList()
        val encoded = encode(valid)
        if (prefs.getString("$id.catalog", null) == encoded) return@synchronized false
        persist(prefs.edit().putString("$id.catalog", encoded))
        true
    }

    fun publicState(): JsonObject = synchronized(lock) {
        val current = dock()
        buildJsonObject {
            put("selected", current.selected.json())
            put("slots", current.json().getValue("slots"))
            putJsonObject("providers") {
                for (id in providerIds) putJsonObject(id) {
                    put("configured", configured(id))
                    if (id == "chatgpt") {
                        val labels = prefs.all["chatgpt.displayNames"] as? String
                        put("displayNames", labels?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
                            ?: JsonObject(emptyMap()))
                    }
                    if (id == "gemini") {
                        val catalog = GoogleModelCatalog(list("gemini.catalog"))
                        put("models", JsonArray(catalog.models.map(::JsonPrimitive)))
                        put("variants", catalog.variants())
                    } else {
                        val ids = models(id)
                        put("models", JsonArray(ids.map(::JsonPrimitive)))
                        if (id == "custom" && customProtocol() == "openai") {
                            val pinned = current.slots.filterNotNull().filter { it.provider == id }.map { it.model }
                            val recognized = (ids + pinned).distinct().filter(CustomModelOptions::recognizesReasoning)
                            put("reasoningModels", JsonArray(recognized.map(::JsonPrimitive)))
                        }
                    }
                    if (id in apiProviderIds) put("hasKey", hasKey(id))
                    if (id == "custom") {
                        put("address", customAddress())
                        put("protocol", customProtocol())
                        put("localWithoutKey", localWithoutKey())
                        put("revision", revision(id))
                        put("options", customOptionsByModel())
                    }
                }
            }
        }
    }

    fun configured(id: String) = synchronized(lock) {
        id in apiProviderIds && (prefs.contains("$id.secret") || (id == "custom" && localWithoutKey()))
    }
    fun hasKey(id: String) = id in apiProviderIds && prefs.contains("$id.secret")
    fun localWithoutKey(): Boolean = synchronized(lock) {
        val saved = prefs.getString("custom.localWithoutKey", null) ?: return@synchronized false
        runCatching { endpoint("custom").let { it.loopback && it.binding == saved } }.getOrDefault(false)
    }
    fun customAddress(): String = prefs.getString("custom.address", "").orEmpty()
    fun customProtocol(): String = prefs.getString("custom.protocol", "openai") ?: "openai"
    private fun endpoint(id: String) = ProviderEndpoint.forProvider(id, customAddress(), customProtocol())

    // Keep model IDs scoped to the connection, including when switching away and back.
    private fun optionsKey(): String {
        val binding = ProviderEndpoint(customAddress(), customProtocol()).binding.toByteArray(Charsets.UTF_8)
        return "custom.options." + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(binding))
    }

    private fun customOptionsByModel(): JsonObject {
        val raw = if (customAddress().isEmpty()) null else prefs.getString(optionsKey(), null)
        return raw?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
    }

    fun customOptions(model: String, connection: ApiConnection): CustomModelOptions = synchronized(lock) {
        check(endpoint("custom") == ProviderEndpoint(connection.baseUrl, connection.protocol)) {
            "自定义接口已更改，请重新选择模型。"
        }
        customOptionsByModel()[model]?.jsonObject?.let(CustomModelOptions::parse) ?: CustomModelOptions()
    }

    fun saveCustomOptions(model: String, expectedRevision: Long, options: CustomModelOptions) = synchronized(lock) {
        check(revision("custom") == expectedRevision) { "连接配置已更改，请重新选择模型。" }
        require(model in models("custom")) { "模型列表已变化，请重新选择模型。" }
        require(customProtocol() == "openai" || options.effort == null || options.effort == "default") {
            "此协议暂不支持调节推理强度。"
        }
        val previous = customOptionsByModel()
        val value = options.json()
        val next = if (value.isEmpty()) previous - model else previous + (model to value)
        if (previous != next) {
            val edit = prefs.edit()
            if (next.isEmpty()) edit.remove(optionsKey()) else edit.putString(optionsKey(), JsonObject(next).toString())
            persist(edit)
        }
    }

    fun connection(id: String): ApiConnection? = synchronized(lock) {
        if (!configured(id)) return@synchronized null
        val target = endpoint(id)
        if (id == "custom" && localWithoutKey()) return@synchronized ApiConnection(target.baseUrl, target.protocol, "")
        val secret = runCatching {
            target.decrypt(id, requireNotNull(prefs.getString("$id.secret", null)), key(id, create = false))
        }.getOrElse { throw IllegalStateException("设备无法解密此提供商的密钥，请重新输入 API Key。") }
        ApiConnection(target.baseUrl, target.protocol, secret)
    }

    // One commit binds the encrypted key, endpoint, catalog and revision to the same account change.
    fun saveAccount(id: String, address: String, protocol: String, newKey: String, manualModel: String,
                    localWithoutKey: Boolean = false) = synchronized(lock) {
        val target = ProviderEndpoint.forProvider(id, address, protocol)
        require(!localWithoutKey || (id == "custom" && target.loopback && newKey.isEmpty())) {
            "免密钥仅适用于本机 localhost 或 127.0.0.1，请留空密钥输入框。"
        }
        val changedEndpoint = id == "custom" &&
            (target.baseUrl != customAddress() || target.protocol != customProtocol())
        require(!changedEndpoint || !hasKey(id) || newKey.isNotBlank() || localWithoutKey) {
            "修改地址或协议后，请为新地址重新输入密钥。"
        }
        require(newKey.length <= 4096 && newKey.all { it.code in 33..126 }) { "API Key 含有空格、换行或无效字符。" }
        val manual = manualModel.trim()
        require(manual.isEmpty() || modelId.matches(manual)) { "请输入有效的模型 ID，例如组织名/模型名。" }
        val edit = prefs.edit()
        val changedLocalMode = id == "custom" && localWithoutKey != this.localWithoutKey()
        if (id == "custom") {
            edit.putString("custom.address", target.baseUrl).putString("custom.protocol", target.protocol)
            if (localWithoutKey) edit.remove("$id.secret").putString("custom.localWithoutKey", target.binding)
            else edit.remove("custom.localWithoutKey")
        }
        if (newKey.isNotEmpty()) {
            val encrypted = runCatching {
                target.encrypt(id, newKey, key(id, create = true))
            }.getOrElse { throw IllegalStateException("设备密钥库未能保存 API Key。") }
            edit.putString("$id.secret", encrypted)
        }
        if (newKey.isNotEmpty() || changedEndpoint || changedLocalMode) {
            edit.remove("$id.catalog").putLong("$id.revision", revision(id) + 1)
        }
        if (changedEndpoint) {
            edit.remove("$id.manual")
            edit.putString("dock", dock().withoutProvider(id).json().toString())
        }
        if (manual.isNotEmpty()) {
            val prior = if (changedEndpoint) emptyList() else list("$id.manual")
            edit.putString("$id.manual", encode((prior + manual).distinct()))
        }
        persist(edit)
    }

    fun removeKey(id: String) = synchronized(lock) {
        require(id in apiProviderIds) { "该提供商使用官方账号登录。" }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        persist(prefs.edit().remove("$id.secret").remove("$id.catalog").putLong("$id.revision", revision(id) + 1))
        store.deleteEntry(alias(id))
    }

    fun revision(id: String) = prefs.getLong("$id.revision", 0)

    fun setCodexModels(catalog: Map<String, String?>) = synchronized(lock) {
        val ids = catalog.keys.asSequence().filter(modelId::matches).take(2000).toList()
        val names = buildJsonObject { for (id in ids) catalog[id]?.let { put(id, it) } }
        persist(prefs.edit().putString("chatgpt.catalog", encode(ids)).putString("chatgpt.displayNames", names.toString()))
    }

    fun discoveryConnection(id: String, expectedRevision: Long): ApiConnection = synchronized(lock) {
        check(revision(id) == expectedRevision) { "连接配置已更改，请重新获取模型。" }
        connection(id) ?: error("请先保存 API Key。")
    }

    fun saveDiscovery(id: String, expectedRevision: Long, found: List<String>) = synchronized(lock) {
        check(configured(id) && revision(id) == expectedRevision) { "连接配置已更改，请重新获取模型。" }
        setModels(id, found)
    }

    private fun key(id: String, create: Boolean): SecretKey {
        val alias = alias(id)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    private fun alias(id: String) = "dev.prism.agent.provider.$id.v1"
    private fun encode(items: List<String>) = JsonArray(items.map(::JsonPrimitive)).toString()
    private fun persist(edit: SharedPreferences.Editor) {
        check(edit.commit()) { "未能保存提供商设置，请检查设备存储空间。" }
    }

    companion object { private val lock = Any() }
}
