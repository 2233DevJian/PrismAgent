package dev.prism.agent.runtime

import com.yugahashimoto.andcode.runtime.local.launchCodexReaderLoop
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Runs only with a new disposable HOME and no credentials. Never logs protocol contents. */
internal suspend fun checkAppServerHandshake(process: Process) = coroutineScope {
    val ended = CompletableDeferred<Unit>()
    val rpc = appServerRpc(process.outputStream, onNotification = { _, _ -> }, onClientError = { ended.complete(Unit) })
    launchCodexReaderLoop(this, process.inputStream.bufferedReader().lineSequence(), rpc) { ended.complete(Unit) }
    launch(Dispatchers.IO) {
        runCatching {
            process.errorStream.use { stream ->
                val buffer = ByteArray(4096)
                while (stream.read(buffer) >= 0) { /* keep native diagnostics off the protocol pipe */ }
            }
        }
    }
    val checking = async(Dispatchers.IO) {
        val initialized = rpc.call("initialize", buildJsonObject {
            put("clientInfo", buildJsonObject { put("name", "prism"); put("version", "1") })
            put("capabilities", buildJsonObject { put("experimentalApi", true) })
        })
        check("userAgent" in initialized) { "Codex 初始化未返回服务标识。" }
        rpc.notify("initialized")
        val status = rpc.call("account/read", buildJsonObject { put("refreshToken", false) })
        val signedOut = when (status["account"]) {
            JsonNull -> true
            null -> {
                val required = status["requiresOpenaiAuth"] as? JsonPrimitive
                required != null && !required.isString && required.booleanOrNull != null
            }
            else -> false
        }
        check(signedOut) { "Codex 临时环境的账号状态检查失败。" }
    }
    try {
        val ok = withTimeoutOrNull(30_000) {
            select<Boolean> {
                checking.onAwait { true }
                ended.onAwait { error("Codex 在启动检查时提前退出。") }
            }
        }
        check(ok == true) { "Codex 会话启动检查超时。" }
    } finally {
        coroutineContext.cancelChildren()
        // Kill the disposable guest before closing a stream that a blocked response writer may own.
        process.terminateAndClose()
    }
}
