package dev.prism.agent.tools

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Stateless Streamable HTTP. Each POST produces one JSON response or an empty notification acknowledgement. */
internal class LoopbackMcp private constructor(private val dispatchForConnection: () -> (String) -> HttpReply) : AutoCloseable {
    constructor(dispatch: (String) -> HttpReply) : this(dispatchForConnection = { dispatch })
    val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    @Volatile private var listener: ServerSocket? = null
    val url: String get() = "http://127.0.0.1:${checkNotNull(listener).localPort}/mcp"
    @Volatile private var closed = false
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue(), { task ->
        Thread(task, "prism-mcp-request").apply { isDaemon = true }
    })

    @Synchronized fun start() {
        check(!closed)
        if (listener != null) return
        val bound = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        listener = bound
        thread(isDaemon = true, name = "prism-mcp-listener") {
            while (!closed && !bound.isClosed) {
                val socket = try { bound.accept() } catch (_: IOException) {
                    if (closed || bound.isClosed) break
                    // Avoid spinning on a temporary descriptor/resource shortage.
                    Thread.sleep(100)
                    continue
                }
                val dispatch = dispatchForConnection()
                synchronized(this) {
                    if (closed) runCatching { socket.close() } else {
                        clients.add(socket)
                        try {
                            workers.execute {
                                try { socket.use { serve(it, dispatch) } } catch (_: IOException) { /* Peer closed. */ }
                                finally { clients.remove(socket) }
                            }
                        } catch (_: RejectedExecutionException) {
                            clients.remove(socket)
                            runCatching { socket.close() }
                        }
                    }
                }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        runCatching { listener?.close() }
        listener = null
        clients.forEach { runCatching { it.close() } }
        workers.shutdownNow()
    }

    private fun serve(socket: Socket, dispatch: (String) -> HttpReply) {
        socket.soTimeout = 4_000
        val reply = try {
            val reader = RequestReader(socket.getInputStream().buffered())
            val request = reader.line().split(' ')
            if (request.size != 3 || request[2] != "HTTP/1.1") throw HttpFailure(400)
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = reader.line()
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon < 1) throw HttpFailure(400)
                val name = line.substring(0, colon).lowercase(Locale.ROOT)
                if (!headerName.matches(name)) throw HttpFailure(400)
                val value = line.substring(colon + 1).trim()
                if (headers.containsKey(name) && name != "accept") throw HttpFailure(400)
                headers[name] = if (name == "accept" && name in headers) "${headers[name]},$value" else value
            }
            val local = "127.0.0.1:${socket.localPort}"
            val host = headers["host"]
            if (host != local && host != "localhost:${socket.localPort}") throw HttpFailure(403)
            if (headers["origin"]?.let { it != "http://$host" } == true) throw HttpFailure(403)
            val authorization = headers["authorization"].orEmpty()
            if (!authorization.startsWith("Bearer ", ignoreCase = true) ||
                !MessageDigest.isEqual(token.toByteArray(), authorization.substring(7).toByteArray())) throw HttpFailure(401)
            if (request[1] != "/mcp") throw HttpFailure(404)
            if (request[0] != "POST") throw HttpFailure(405)
            if (headers["content-type"]?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) != "application/json")
                throw HttpFailure(415)
            if (headers["mcp-protocol-version"]?.let { it !in mcpVersions } == true) throw HttpFailure(400)
            val expect = headers["expect"]
            if (expect != null && !expect.equals("100-continue", ignoreCase = true)) throw HttpFailure(417)
            val bytes = reader.body(headers) {
                if (expect != null) socket.getOutputStream().apply {
                    write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
            val body = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            dispatch(body)
        } catch (e: HttpFailure) { HttpReply(e.status) }
          catch (e: SocketTimeoutException) { HttpReply(408) }
          catch (e: CharacterCodingException) { HttpReply(400) }
        val label = when (reply.status) {
            200 -> "OK"; 202 -> "Accepted"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 408 -> "Request Timeout"; 411 -> "Length Required"
            413 -> "Content Too Large"; 415 -> "Unsupported Media Type"; 417 -> "Expectation Failed"; 431 -> "Request Header Fields Too Large"
            else -> "Bad Request"
        }
        val payload = reply.body.toByteArray()
        val response = buildString {
            append("HTTP/1.1 ${reply.status} $label\r\n")
            if (payload.isNotEmpty()) append("Content-Type: application/json\r\n")
            if (reply.status == 401) append("WWW-Authenticate: Bearer\r\n")
            if (reply.status == 405) append("Allow: POST\r\n")
            append("Cache-Control: no-store\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
        }
        socket.getOutputStream().apply { write(response.toByteArray(Charsets.US_ASCII)); write(payload); flush() }
    }

    private class HttpFailure(val status: Int) : Exception()

    private class RequestReader(private val input: BufferedInputStream) {
        private val started = System.nanoTime()
        private var headerBytes = 0
        private var chunkBytes = 0
        private fun checkTime() {
            if (System.nanoTime() - started > 8_000_000_000L) throw HttpFailure(408)
        }

        fun line(chunkFraming: Boolean = false): String {
            val buffer = ByteArrayOutputStream()
            while (true) {
                checkTime()
                val c = input.read()
                val consumed = if (c == 13) 2 else 1
                if (chunkFraming) {
                    chunkBytes += consumed
                    if (chunkBytes > 6 * MAX_BODY || buffer.size() > 16_384) throw HttpFailure(413)
                } else {
                    headerBytes += consumed
                    if (headerBytes > 16_384) throw HttpFailure(431)
                }
                if (c == 13 && input.read() == 10) return buffer.toString("US-ASCII")
                if (c != 9 && c !in 32..126) throw HttpFailure(400)
                buffer.write(c)
            }
        }

        private fun bytes(size: Int): ByteArray {
            val result = ByteArray(size)
            var offset = 0
            while (offset < size) {
                checkTime()
                val read = input.read(result, offset, size - offset)
                if (read <= 0) throw HttpFailure(400)
                offset += read
            }
            return result
        }

        fun body(headers: Map<String, String>, ready: () -> Unit): ByteArray {
            val encoding = headers["transfer-encoding"]
            val length = headers["content-length"]
            if (encoding != null) {
                if (length != null || !encoding.equals("chunked", ignoreCase = true)) throw HttpFailure(400)
                ready()
                val result = ByteArrayOutputStream()
                while (true) {
                    val header = line(chunkFraming = true)
                    val delimiter = header.indexOf(';')
                    val raw = if (delimiter < 0) header else header.substring(0, delimiter).trimEnd(' ', '\t')
                    if (!hex.matches(raw)) throw HttpFailure(400)
                    val count = raw.toLongOrNull(16) ?: throw HttpFailure(413)
                    if (count > MAX_BODY - result.size()) throw HttpFailure(413)
                    if (count == 0L) {
                        headerBytes = 0
                        while (line().isNotEmpty()) { /* Ignore bounded optional trailers. */ }
                        return result.toByteArray()
                    }
                    result.write(bytes(count.toInt()))
                    if (line(chunkFraming = true).isNotEmpty()) throw HttpFailure(400)
                }
            }
            if (length == null) throw HttpFailure(411)
            if (!decimal.matches(length)) throw HttpFailure(400)
            val size = length.toLongOrNull() ?: throw HttpFailure(413)
            if (size > MAX_BODY) throw HttpFailure(413)
            if (size > 0) ready()
            return bytes(size.toInt())
        }
    }
    companion object {
        fun bindOnAccept(handler: () -> (String) -> HttpReply) = LoopbackMcp(dispatchForConnection = handler)
        private const val MAX_BODY = 512 * 1024
        private val headerName = Regex("[a-z0-9!#$%&'*+.^_`|~-]+")
        private val decimal = Regex("[0-9]+")
        private val hex = Regex("[a-fA-F0-9]+")
    }
}
