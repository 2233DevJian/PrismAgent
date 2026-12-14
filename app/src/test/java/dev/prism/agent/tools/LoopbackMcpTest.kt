package dev.prism.agent.tools

import java.net.Socket
import java.net.URI
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LoopbackMcpTest {
    private fun request(server: LoopbackMcp, body: String, method: String = "POST", bearer: String = server.token,
                        host: String = URI(server.url).authority, extra: String = "",
                        framing: String = "Content-Length: ${body.toByteArray().size}"): Pair<Int, String> {
        return Socket("127.0.0.1", URI(server.url).port).use { socket ->
            socket.soTimeout = 7_000
            val headers = "$method /mcp HTTP/1.1\r\nHost: $host\r\nAuthorization: Bearer $bearer\r\n" +
                "Accept: application/json, text/event-stream\r\nContent-Type: application/json\r\n$extra$framing\r\n\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray()); write(body.toByteArray()); flush() }
            val response = socket.getInputStream().reader().readText()
            response.substringBefore("\r\n").split(' ')[1].toInt() to response.substringAfter("\r\n\r\n")
        }
    }

    @Test fun initializeEnumerateAndCallThroughRealSocket() {
        val rpc = McpProtocol { name, _ -> buildJsonObject { put("called", name) } }
        LoopbackMcp(rpc::handle).use { server ->
            server.start()
            fun rpc(body: String) = Json.parseToJsonElement(request(server, body).also { assertEquals(200, it.first) }.second).jsonObject
            val init = rpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
            assertEquals("2025-06-18", init.getValue("result").jsonObject.getValue("protocolVersion").jsonPrimitive.content)
            assertEquals(202 to "", request(server, """{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
            val listed = rpc("""{"jsonrpc":"2.0","id":"a","method":"tools/list"}""")
            val names = listed.getValue("result").jsonObject.getValue("tools").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertEquals(names.size, names.toSet().size)
            assertTrue(names.containsAll(listOf("device_status", "search_calendar_events", "delete_calendar_event",
                "read_screen", "wait_for_app", "capture_screen", "list_task_files", "read_task_file", "write_artifact")))
            assertEquals(phoneToolNames, names.toSet())
            val result = rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"device_status","arguments":{}}}""")
            assertTrue(result["result"].toString().contains("device_status"))
        }
    }

    @Test fun screenshotIsAnImageWithItsActionToken() {
        val rpc = McpProtocol { _, _ -> buildJsonObject {
            put("snapshotId", "window1"); put("data", "AQID"); put("mimeType", "image/jpeg")
        } }
        val body = rpc.handle("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"capture_screen"}}""").body
        val content = Json.parseToJsonElement(body).jsonObject.getValue("result").jsonObject.getValue("content").jsonArray
        assertTrue("window1" in content[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertFalse("AQID" in content[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("image", content[1].jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test fun visualReadScreenDeliversImageAndCurrentTokenInOneReply() {
        val rpc = McpProtocol { _, _ -> buildJsonObject {
            put("snapshotMode", "visual"); put("snapshotId", "current"); put("packageName", "com.tencent.mm")
            put("mimeType", "image/jpeg"); put("data", "AQID")
        } }
        val reply = rpc.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"read_screen"}}""")
        val blocks = Json.parseToJsonElement(reply.body).jsonObject.getValue("result").jsonObject.getValue("content").jsonArray
        assertEquals(2, blocks.size)
        val metadata = Json.parseToJsonElement(blocks[0].jsonObject.getValue("text").jsonPrimitive.content).jsonObject
        assertEquals("current", metadata.getValue("snapshotId").jsonPrimitive.content)
        assertFalse("data" in metadata)
        assertEquals("image", blocks[1].jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("AQID", blocks[1].jsonObject.getValue("data").jsonPrimitive.content)
    }

    @Test fun protectedScreenReturnsMachineReadableHandoffReason() {
        val rpc = McpProtocol { _, _ -> throw HumanActionRequired("请解开应用锁。") }
        val reply = rpc.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"open_app"}}""")
        val result = Json.parseToJsonElement(reply.body).jsonObject.getValue("result").jsonObject
        assertTrue(result.getValue("isError").jsonPrimitive.boolean)
        val message = result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        val reason = Json.parseToJsonElement(message).jsonObject
        assertEquals("human_action_required", reason.getValue("status").jsonPrimitive.content)
        assertEquals("请解开应用锁。", reason.getValue("reason").jsonPrimitive.content)
    }

    @Test fun qqDigestReadsOnlyQqAndDeliversPlainText() {
        val empty = JsonObject(emptyMap())
        assertEquals("com.tencent.mobileqq", qqDigestArguments("read_screen", empty)["packageName"]?.jsonPrimitive?.content)
        assertThrows(ToolProblem::class.java) { qqDigestArguments("tap_element", empty) }
        assertThrows(ToolProblem::class.java) { qqDigestArguments("write_artifact", buildJsonObject { put("format", "md") }) }
        assertThrows(ToolProblem::class.java) { qqDigestArguments("write_artifact", buildJsonObject { putJsonArray("format") {} }) }
        assertThrows(ToolProblem::class.java) { qqDigestArguments("capture_screen", buildJsonObject { put("packageName", "other.app") }) }
    }

    @Test fun rejectsWrongBearerHostOriginVersionMethodAndFramingBeforeDispatch() {
        LoopbackMcp { fail("must not dispatch invalid requests"); HttpReply(200) }.use { server ->
            server.start()
            assertEquals(401, request(server, "", bearer = "expired").first)
            assertEquals(403, request(server, "", host = "another-host").first)
            assertEquals(403, request(server, "", extra = "Origin: https://example.org\r\n").first)
            assertEquals(400, request(server, "", extra = "MCP-Protocol-Version: unknown\r\n").first)
            assertEquals(405, request(server, "", method = "GET").first)
            assertEquals(413, request(server, "", framing = "Content-Length: 999999999").first)
            assertEquals(400, request(server, "", extra = "Transfer-Encoding: chunked\r\n").first)
            assertEquals(400, request(server, "", extra = "Content-Length: 0\r\n").first)
        }
    }

    @Test fun supportsChunkedJsonAndSurfacesToolFailures() {
        val rpc = McpProtocol { _, _ -> throw ToolProblem("请授予权限") }
        LoopbackMcp(rpc::handle).use { server ->
            server.start()
            val json = """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"create_calendar_reminder"}}"""
            val chunks = "${json.length.toString(16)}\r\n$json\r\n0\r\n\r\n"
            val reply = request(server, chunks, framing = "Transfer-Encoding: chunked")
            val result = Json.parseToJsonElement(reply.second).jsonObject.getValue("result").jsonObject
            assertTrue(result.getValue("isError").jsonPrimitive.boolean)
            assertTrue(reply.second.contains("请授予权限"))
            assertEquals(400, request(server, "invalid").first)
            assertEquals(400, request(server, """{"jsonrpc":"2.0","id":true,"method":"ping"}""").first)
        }
    }

    @Test fun manySmallChunksCanCarryAValidRequest() {
        LoopbackMcp { body -> HttpReply(200, body.length.toString()) }.use { server ->
            server.start()
            val body = "1 ;tag=v\r\na\r\n".repeat(3500) + "0\r\n\r\n"
            assertEquals(200 to "3500", request(server, body, framing = "Transfer-Encoding: chunked"))
        }
    }

    @Test fun clientCanWaitForContinueBeforeSendingItsBody() {
        LoopbackMcp { body -> HttpReply(200, body) }.use { server ->
            server.start()
            val endpoint = URI(server.url)
            Socket(endpoint.host, endpoint.port).use { socket ->
                socket.soTimeout = 2_000
                val output = socket.getOutputStream()
                val reader = socket.getInputStream().bufferedReader()
                output.write(("POST /mcp HTTP/1.1\r\nHost: ${endpoint.authority}\r\n" +
                    "Authorization: Bearer ${server.token}\r\nContent-Type: application/json\r\n" +
                    "Expect: 100-continue\r\nContent-Length: 2\r\n\r\n").toByteArray())
                output.flush()
                assertEquals("HTTP/1.1 100 Continue", reader.readLine())
                assertEquals("", reader.readLine())
                output.write("{}".toByteArray())
                output.flush()
                assertEquals("HTTP/1.1 200 OK", reader.readLine())
            }
        }
    }
}
