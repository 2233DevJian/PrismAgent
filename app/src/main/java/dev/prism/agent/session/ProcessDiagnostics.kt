package dev.prism.agent.session

import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only the category is retained or displayed. stderr may contain OAuth URLs and credentials. */
internal class ProcessDiagnostics {
    private val drained = CountDownLatch(1)
    @Volatile private var category: String? = null

    fun drain(stream: InputStream) {
        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(2048)
                var overlap = ""
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    val text = overlap + String(buffer, 0, count)
                    for ((label, markers) in categories) {
                        if (markers.any { marker -> text.contains(marker, ignoreCase = true) }) {
                            category = label
                            break
                        }
                    }
                    // Even a child emitting a single huge line has bounded buffering.
                    overlap = text.takeLast(48)
                }
            }
        } finally {
            drained.countDown()
        }
    }

    fun disconnect(child: Process): IllegalStateException {
        // stdout EOF may precede both process reaping and the final stderr read. Never wait
        // indefinitely for a descendant that inherited one of the pipe handles.
        val exit = runCatching {
            if (child.waitFor(200, TimeUnit.MILLISECONDS)) child.exitValue() else null
        }.getOrNull()
        runCatching { drained.await(200, TimeUnit.MILLISECONDS) }
        val details = listOfNotNull(exit?.let { "退出码 $it" }, category?.let { "错误提示涉及$it" })
        val suffix = if (details.isEmpty()) "" else details.joinToString("，", "（", "）")
        return IllegalStateException("Codex 子进程已断开$suffix")
    }

    private companion object {
        val categories = listOf(
            "配置解析" to listOf("error loading config", "failed to load config", "failed to parse config",
                "error parsing", "toml parse error", "invalid configuration", "unknown variant"),
            "网络连接" to listOf("dns error", "failed to lookup address", "network is unreachable",
                "connection refused", "connection timed out", "certificate verify failed"),
            "文件或依赖缺失" to listOf("no such file or directory", "cannot find executable",
                "error while loading shared libraries", "library not found", "cannot locate symbol"),
            "权限" to listOf("permission denied", "operation not permitted"),
            "系统资源" to listOf("no space left on device", "resource temporarily unavailable",
                "cannot allocate memory", "failed to spawn thread"),
            "端口占用" to listOf("address already in use"),
        )
    }
}
