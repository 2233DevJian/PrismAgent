package dev.prism.agent.runtime

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimePayloadTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun freshInstallCreatesExplicitCodexHomeAndPreservesItOnRetry() {
        val home = files.root.resolve("home")
        ensureCodexHome(home)
        val codexHome = home.resolve(".codex")
        assertTrue(codexHome.isDirectory)
        val existing = codexHome.resolve("existing-user-state").apply { writeText("preserved") }
        ensureCodexHome(home)
        assertEquals("preserved", existing.readText())
        assertFalse(appServerArguments().any { "mcp_servers" in it })
    }

    @Test fun rejectsMissingHostAndTruncatedOrCorruptPayloads() {
        val host = files.root.resolve("libguest_codex_host.so")
        val bytes = "actual host bytes".toByteArray()
        val item = PayloadFile(true, host.name, bytes.size.toLong(), bytes.inputStream().use(::sha256Hex))
        assertThrows(IllegalStateException::class.java) { item.checkFile(host) }
        host.writeBytes(bytes.copyOf(bytes.size - 1))
        assertThrows(IllegalStateException::class.java) { item.checkFile(host) }
        host.writeBytes(ByteArray(bytes.size))
        assertThrows(IllegalStateException::class.java) { item.checkFile(host) }
        host.writeBytes(bytes)
        item.checkFile(host)
    }

    @Test fun failedReplacementPreservesLastUsableFileAndCanRetry() {
        val destination = files.newFile("asset").apply { writeText("previous") }
        assertThrows(IllegalStateException::class.java) {
            replaceFile(destination) { it.writeText("interrupted"); error("simulated verification failure") }
        }
        assertEquals("previous", destination.readText())
        assertEquals(setOf("asset"), files.root.list()!!.toSet())
        replaceFile(destination) { it.writeText("complete") }
        assertEquals("complete", destination.readText())
    }

    @Test fun guestMountsBothOfficialBinariesAsSiblings() {
        assertEquals("/usr/local/bin/codex", guestExecutables["libguest_codex.so"])
        assertEquals("/usr/local/bin/codex-code-mode-host", guestExecutables["libguest_codex_host.so"])
    }

    @Test fun launchRestrictsBearerToExplicitLoopbackAndChatgptLogin() {
        for (bad in listOf("https://example.com/mcp", "http://127.0.0.1:0/mcp",
            "http://127.0.0.1:8888/mcp?other=1", "http://127.0.0.1:1@m.example/mcp")) {
            assertThrows(IllegalArgumentException::class.java) { appServerArguments(bad) }
        }
        val args = appServerArguments("http://127.0.0.1:44444/mcp")
        assertEquals("app-server", args.last())
        assertTrue("model=\"gpt-6.2-sol\"" in args)
        assertFalse(args.any { it.startsWith("model_reasoning_effort=") })
        assertTrue("forced_login_method=\"chatgpt\"" in args)
        assertTrue("mcp_servers.prism.bearer_token_env_var=\"PRISM_MCP_TOKEN\"" in args)
    }
}
