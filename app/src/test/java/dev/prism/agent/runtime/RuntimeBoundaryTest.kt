package dev.prism.agent.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class RuntimeBoundaryTest {
    @Test fun dnsFailuresCanRetryAndInterruptedStartupKeepsItsInterruptFlag() {
        val failed = CompletableFuture<Unit>().apply { completeExceptionally(IllegalStateException("offline")) }
        awaitInitialDnsRefresh(failed)
        var callbacks = 0
        refreshDnsSafely { callbacks++; error("network changed") }
        refreshDnsSafely { callbacks++ }
        assertEquals(2, callbacks)
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { awaitInitialDnsRefresh(CompletableFuture<Unit>()) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    private class Child(private val stdout: InputStream) : Process() {
        var destroyed = false
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = stdout
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() { destroyed = true; stdout.close() }
    }

    @Test fun pidDeadlineTearsDownStalledChildAndDoesNotConsumeProtocolBytes() {
        val pipe = PipedInputStream()
        PipedOutputStream(pipe).use { sender ->
            sender.write('3'.code)
            val stalled = Child(pipe)
            val error = assertThrows(IllegalStateException::class.java) { TracedProcess.attach(stalled, 100L) }
            assertTrue(error.message.orEmpty().contains("超时"))
            assertTrue(stalled.destroyed)
        }
        val child = Child("123\nfirst-response\n".byteInputStream())
        assertEquals("first-response\n", TracedProcess.attach(child, 2_000L).inputStream.bufferedReader().readText())
        assertFalse(child.destroyed)
        val malformed = Child("error\n".byteInputStream())
        assertThrows(IllegalStateException::class.java) { TracedProcess.attach(malformed, 2_000L) }
        assertTrue(malformed.destroyed)
    }

    @Test fun readerProcessesNotificationsWhileServerRequestResponseIsBlocked() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val notification = CompletableDeferred<String>()
        val release = CountDownLatch(1)
        val response = CompletableDeferred<String>()
        val output = object : ByteArrayOutputStream() {
            override fun flush() {
                writing.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                response.complete(toString(Charsets.UTF_8.name()))
            }
        }
        val rpc = appServerRpc(output, { method, _ -> notification.complete(method) }, { response.completeExceptionally(it) })
        launch(Dispatchers.IO) {
            rpc.receiveLine("""{"id":"server-1","method":"unhandled","params":{}}""")
            rpc.receiveLine("""{"method":"still-reading","params":{}}""")
        }
        try {
            withTimeout(3_000L) {
                writing.await()
                assertEquals("still-reading", notification.await())
            }
        } finally {
            release.countDown()
        }
        val message = Json.parseToJsonElement(withTimeout(3_000L) { response.await() }).jsonObject
        assertEquals("server-1", message["id"]?.jsonPrimitive?.content)
        assertEquals("-32601", message["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }
}
