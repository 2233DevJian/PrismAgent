package dev.prism.agent.runtime

import android.system.Os
import android.system.OsConstants
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** SIGQUIT asks the packaged PRoot to terminate every guest it traces before exiting. */
internal class TracedProcess private constructor(private val tracer: Process, private val tracerPid: Int) : Process() {
    override fun getOutputStream() = tracer.outputStream
    override fun getInputStream() = tracer.inputStream
    override fun getErrorStream() = tracer.errorStream
    override fun waitFor() = tracer.waitFor()
    override fun waitFor(timeout: Long, unit: TimeUnit) = tracer.waitFor(timeout, unit)
    override fun exitValue() = tracer.exitValue()
    override fun isAlive() = tracer.isAlive

    override fun destroy() {
        // The host shell execs PRoot without forking, so the recorded PID belongs to this child.
        if (tracer.isAlive) runCatching { Os.kill(tracerPid, OsConstants.SIGQUIT) }
    }

    override fun destroyForcibly(): Process {
        destroy()
        try {
            if (!tracer.waitFor(2, TimeUnit.SECONDS)) tracer.destroyForcibly()
        } catch (_: InterruptedException) {
            try { tracer.destroyForcibly() } finally { Thread.currentThread().interrupt() }
        }
        return this
    }

    companion object {
        fun start(builder: ProcessBuilder) = attach(builder.start(), 5_000L)

        internal fun attach(process: Process, timeoutMillis: Long): TracedProcess {
            val header = FutureTask { readPid(process.inputStream) }
            try {
                Thread(header, "prism-runtime-pid").apply { isDaemon = true; start() }
                return TracedProcess(process, header.get(timeoutMillis, TimeUnit.MILLISECONDS))
            } catch (e: Throwable) {
                header.cancel(true)
                try {
                    process.terminateAndClose()
                } finally {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                }
                throw when (e) {
                    is TimeoutException -> IllegalStateException("等待 Linux 子进程编号超时。", e)
                    is ExecutionException -> e.cause ?: e
                    else -> e
                }
            }
        }

        private fun readPid(input: InputStream): Int {
            // Read exactly one line. Buffering here would steal the first JSON-RPC response.
            val digits = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == '\n'.code) break
                check(c in '0'.code..'9'.code && digits.length < 10) { "无法获取 Linux 子进程编号。" }
                digits.append(c.toChar())
            }
            return digits.toString().toIntOrNull()?.takeIf { it > 1 } ?: error("无法获取 Linux 子进程编号。")
        }
    }
}

/** Kill before closing stdin: a writer blocked on the child's pipe may still own the stream lock. */
internal fun Process.terminateAndClose() {
    runCatching { destroyForcibly() }.onFailure { runCatching { destroy() } }
    closePipes()
}

internal fun Process.closePipes() {
    runCatching { outputStream.close() }
    runCatching { inputStream.close() }
    runCatching { errorStream.close() }
}
