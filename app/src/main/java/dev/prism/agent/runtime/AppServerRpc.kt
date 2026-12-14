package dev.prism.agent.runtime

import com.yugahashimoto.andcode.runtime.local.CodexJsonRpcClient
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/** Never hold up the stdout reader waiting for the stdin pipe or its write mutex. */
internal fun CoroutineScope.appServerRpc(
    stdin: OutputStream,
    onNotification: (String, JsonElement?) -> Unit,
    onClientError: (Throwable) -> Unit,
): CodexJsonRpcClient {
    lateinit var client: CodexJsonRpcClient
    client = CodexJsonRpcClient(stdin, onNotification, onServerRequest = { id, _, _ ->
        launch(Dispatchers.IO) {
            try {
                client.respondError(id, -32601, "Unsupported server request")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onClientError(e)
            }
        }
    }, onClientError = onClientError)
    return client
}
