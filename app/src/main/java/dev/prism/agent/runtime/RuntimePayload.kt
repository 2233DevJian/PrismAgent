package dev.prism.agent.runtime

import dev.prism.agent.tools.phoneToolNames
import dev.prism.agent.session.PHONE_MODEL
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class PayloadFile(val native: Boolean, val path: String, val size: Long, val sha256: String) {
    fun checkFile(file: File) {
        check(file.isFile && file.length() == size && file.inputStream().use(::sha256Hex) == sha256) {
            "运行文件校验失败：$path。请重新安装完整 APK。"
        }
    }
}

internal fun sha256Hex(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun replaceFile(destination: File, write: (File) -> Unit) {
    val parent = checkNotNull(destination.parentFile)
    parent.mkdirs()
    val temporary = File.createTempFile(".prism-", ".tmp", parent)
    try {
        write(temporary)
        Files.move(temporary.toPath(), destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}

internal const val CODEX_VERSION = "0.172.0"
internal const val CODEX = "/usr/local/bin/codex"
internal const val CODE_MODE_HOST = "/usr/local/bin/codex-code-mode-host"
internal val guestExecutables = mapOf(
    "libguest_busybox.so" to "/bin/busybox",
    "libguest_musl.so" to "/lib/ld-musl-aarch64.so.1",
    "libguest_codex.so" to CODEX,
    "libguest_codex_host.so" to CODE_MODE_HOST,
)

internal fun ensureCodexHome(guestHome: File) {
    val account = File(guestHome, ".codex")
    check(account.isDirectory || account.mkdirs()) { "无法创建 Codex 账号目录。" }
}

internal fun appServerArguments(mcpUrl: String? = null): List<String> {
    val options = mutableListOf(
        "forced_login_method=\"chatgpt\"",
        "model=\"$PHONE_MODEL\"",
        "cli_auth_credentials_store=\"file\"",
        "approval_policy=\"never\"",
        "sandbox_mode=\"read-only\"",
        "web_search=\"disabled\"",
        "features.shell_tool=false",
        "features.unified_exec=false",
        "features.apps=false",
        "features.code_mode_host=true",
    )
    if (mcpUrl != null) {
        val match = requireNotNull(Regex("""http://127\.0\.0\.1:([0-9]{1,5})/mcp""").matchEntire(mcpUrl)) {
            "工具服务必须使用本机回环地址。"
        }
        require(match.groupValues[1].toInt() in 1..65535)
        options += listOf(
            "mcp_servers.prism.url=\"$mcpUrl\"",
            "mcp_servers.prism.bearer_token_env_var=\"PRISM_MCP_TOKEN\"",
            "mcp_servers.prism.enabled_tools=" + phoneToolNames.joinToString(prefix = "[", postfix = "]") { "\"$it\"" },
            "mcp_servers.prism.default_tools_approval_mode=\"approve\"",
            "mcp_servers.prism.required=true",
        )
    }
    return listOf(CODEX) + options.flatMap { listOf("-c", it) } + "app-server"
}
