package dev.prism.agent.session

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import kotlinx.serialization.json.*

class ProviderSettingsTest {
    @Test fun customReasoningFollowsTheRawModelAndCanBeOverriddenPerModel() {
        val defaults = CustomModelOptions(displayName = "gpt-6.2-sol")
        for (id in listOf("gpt-6.2-sol", "openai/gpt-5.1", "GPT-6.1-Terra")) {
            assertEquals("medium", defaults.effortFor(id, "openai"))
            assertEquals("default", defaults.copy(effort = "default").effortFor(id, "openai"))
            assertEquals("default", defaults.effortFor(id, "anthropic"))
        }
        for (id in listOf("my-model", "gpt-4o", "gpt-5-chat-latest", "my-gpt-6.2-sol")) {
            assertEquals("default", defaults.effortFor(id, "openai"))
            assertEquals("high", defaults.copy(effort = "high").effortFor(id, "openai"))
        }
        for (value in phoneEfforts + "default") {
            val options = defaults.copy(effort = value)
            assertEquals(options, CustomModelOptions.parse(options.json()))
        }
        assertThrows(IllegalArgumentException::class.java) { defaults.copy(effort = "unknown") }
    }

    @Test fun customOptionsRoundTripWithoutConvertingDefaultsIntoExplicitZeros() {
        val options = CustomModelOptions("写作", 0.0, 0.375, 999, 1048576)
        assertEquals(options, CustomModelOptions.parse(options.json()))
        val defaults = CustomModelOptions.parse(buildJsonObject {
            put("displayName", " "); put("topP", JsonNull); put("contextLimit", 0); put("maxOutputTokens", "")
        })
        assertEquals(CustomModelOptions(), defaults)
        assertTrue(defaults.json().isEmpty())
        for ((key, value) in listOf("displayName" to "a".repeat(49), "displayName" to "a\nb",
            "topP" to "NaN", "topP" to "1.1", "temperature" to "-1", "temperature" to "2.01",
            "contextLimit" to "0.5", "contextLimit" to "1000", "maxOutputTokens" to "0", "maxOutputTokens" to "1048577")) {
            assertThrows(IllegalArgumentException::class.java) { CustomModelOptions.parse(buildJsonObject { put(key, value) }) }
        }
    }

    @Test fun legacyGoogleSlotsCoalesceWithoutMovingTheActiveSlotOrChangingThirdPartyIds() {
        val custom = ProviderModel("custom", "gemini-4-neon-high")
        val dock = ModelDock(listOf(ProviderModel("gemini", "gemini-4-neon-medium"), custom,
            ProviderModel("gemini", "gemini-4-neon-high")), 2)
        val restored = ModelDock.read(dock.json().toString())
        assertEquals(listOf(null, custom, ProviderModel("gemini", "gemini-4-neon")), restored.slots)
        assertEquals(2, restored.active)
        assertEquals(restored, ModelDock.read(restored.json().toString()))
    }
    @Test fun connectionSecretsAuthenticateTheProviderProtocolAndFullEndpoint() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val endpoint = ProviderEndpoint.forProvider("custom", "https://EXAMPLE.org:443/v1/", "openai")
        assertEquals("https://example.org/v1", endpoint.baseUrl)
        val ciphertext = endpoint.encrypt("custom", "unit-test-secret", key)
        assertEquals("unit-test-secret", endpoint.decrypt("custom", ciphertext, key))
        assertNotEquals(ciphertext, endpoint.encrypt("custom", "unit-test-secret", key))
        for (other in listOf(endpoint.copy(baseUrl = "https://other.example/v1"),
            endpoint.copy(baseUrl = "https://example.org/v2"), endpoint.copy(protocol = "anthropic"))) {
            assertThrows(AEADBadTagException::class.java) { other.decrypt("custom", ciphertext, key) }
        }
        assertThrows(AEADBadTagException::class.java) { endpoint.decrypt("deepseek", ciphertext, key) }
        val modified = Base64.getDecoder().decode(ciphertext).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(AEADBadTagException::class.java) { endpoint.decrypt("custom", Base64.getEncoder().encodeToString(modified), key) }
    }

    @Test fun rejectsCredentialsAndAmbiguousAddressesBeforePersistingThem() {
        for (address in listOf("", "example.org", "http://example.org/v1", "https://a:b@example.org",
            "https://example.org/v1?key=test", "https://example.org/#frag", "https://example.org:/",
            "https://example.org:65536/", "https://example.org/%2Fv1", "https://example.org/v1/../v2",
            "http://localhost.example.org", "http://127.0.0.1.example.org", "http://127.1", "http://127.0.0.1@remote.example.org")) {
            assertThrows(IllegalArgumentException::class.java) { ProviderEndpoint.forProvider("custom", address, "openai") }
        }
        assertThrows(IllegalArgumentException::class.java) { ProviderEndpoint.forProvider("custom", "https://example.org", "unknown") }
        assertEquals(ProviderEndpoint("https://example.org:8443/proxy/v1", "anthropic"),
            ProviderEndpoint.forProvider("custom", "https://example.org:8443/proxy/v1/", "anthropic"))
        assertTrue(ProviderEndpoint.forProvider("custom", "http://LOCALHOST:8080/v1", "openai").loopback)
        assertTrue(ProviderEndpoint.forProvider("custom", "http://127.0.0.1", "openai").loopback)
        assertFalse(ProviderEndpoint.forProvider("custom", "https://localhost.example.org", "openai").loopback)
    }

    @Test fun officialProvidersAlwaysUseTheirOwnTargetAndProtocol() {
        assertEquals(ProviderEndpoint("https://api.anthropic.com/v1", "anthropic"),
            ProviderEndpoint.forProvider("claude", "https://elsewhere.example", "openai"))
        assertEquals(ProviderEndpoint("https://api.deepseek.com", "openai"),
            ProviderEndpoint.forProvider("deepseek", "https://elsewhere.example", "anthropic"))
        for (id in listOf("chatgpt", "gemini", "unknown")) assertThrows(IllegalArgumentException::class.java) {
            ProviderEndpoint.forProvider(id, "https://elsewhere.example", "openai")
        }
    }

    @Test fun slotsPreserveProviderIdentityAndActiveChoiceAcrossEditsAndReloads() {
        val initial = ModelDock.read(null)
        assertEquals(ProviderModel("chatgpt", "gpt-6.2-sol"), initial.selected)
        val deepseek = ProviderModel("deepseek", "same-model")
        val custom = ProviderModel("custom", "same-model")
        val full = initial.set(1, deepseek).set(2, custom).select(custom)
        assertEquals(initial.set(1, deepseek), full.withoutProvider("custom"))
        assertEquals(deepseek, full.select(deepseek).withoutProvider("custom").selected)
        assertEquals(initial, initial.set(0, custom).withoutProvider("custom"))
        assertEquals(custom, ModelDock.read(full.json().toString()).selected)
        assertEquals(custom, full.set(1, null).selected)
        val next = ProviderModel("gemini", "discovered-model")
        assertEquals(next, full.set(2, next).selected)
        assertEquals(initial.selected, full.set(2, null).selected)
        assertThrows(IllegalArgumentException::class.java) { full.set(0, custom) }
        assertThrows(IllegalArgumentException::class.java) { full.set(3, next) }
        assertThrows(IllegalArgumentException::class.java) { full.select(next) }
        assertThrows(IllegalArgumentException::class.java) { initial.set(0, null) }
    }
}
