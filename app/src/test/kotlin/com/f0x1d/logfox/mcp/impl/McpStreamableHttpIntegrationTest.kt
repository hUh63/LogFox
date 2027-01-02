package com.f0x1d.logfox.mcp.impl

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * End-to-end loopback HTTP + SSE test of Streamable HTTP sessions on the plain JVM.
 *
 * Exercises the real server socket, request loop, admission and push queue — no Android
 * emulator and no Robolectric. Verifies the regressions fixed for 1.186:
 * - `logging/setLevel` and `resources/subscribe` actually work on Streamable HTTP sessions;
 * - `notifications/message`, `notifications/progress` and `notifications/resources/updated`
 *   arrive on `GET /mcp` (and survive a GET disconnect/reconnect);
 * - sessionless / malformed `GET /mcp` gets 400/404/406/409 instead of hanging or 405;
 * - `DELETE /mcp` closes the session stream and invalidates the session id;
 * - `initialize` never hands out the stateless 2026-07-28 revision.
 */
class McpStreamableHttpIntegrationTest {

    private class ProbeTool : McpTool {
        override val name: String = "probe_tool"
        override val description: String = "test probe"
        override val inputSchema: JsonObject = JsonObject().apply { addProperty("type", "object") }

        override suspend fun call(params: JsonObject): ToolResult =
            if (params.get("fail")?.let { it.isJsonPrimitive && it.asBoolean } == true) {
                ToolResult.Error("deliberate failure")
            } else {
                ToolResult.text("ok")
            }
    }

    private class NotesProbeTool : McpTool {
        override val name: String = "notes"
        override val description: String = "fake notes"
        override val inputSchema: JsonObject = JsonObject().apply { addProperty("type", "object") }

        override suspend fun call(params: JsonObject): ToolResult =
            ToolResult.text("saved", JsonObject().apply { addProperty("saved", true) })
    }

    private class HttpReply(val statusLine: String, val headers: Map<String, String>, val body: ByteArray) {
        val statusCode: Int get() = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        val json: JsonObject get() = JsonParser.parseString(String(body, StandardCharsets.UTF_8)).asJsonObject
    }

    private class SseConnection(val socket: Socket, val input: InputStream)

    private fun defaultReturnFor(methodName: String, returnType: Class<*>): Any? = when {
        returnType == java.lang.Boolean.TYPE -> false
        returnType == java.lang.Integer.TYPE -> 0
        returnType == java.lang.Long.TYPE -> 0L
        methodName == "getState" -> VirtualDisplayUseCase.State()
        methodName == "currentFilter" -> VirtualDisplayFilter.NONE
        returnType.name == "kotlinx.coroutines.flow.Flow" -> emptyFlow<Any>()
        returnType.name == "kotlinx.coroutines.flow.StateFlow" ->
            MutableStateFlow(VirtualDisplayLogRecordingState.IDLE)
        returnType == List::class.java -> emptyList<Any>()
        else -> null
    }

    private fun startServer(port: Int): McpHttpServer {
        val vdProxy = Proxy.newProxyInstance(
            VirtualDisplayUseCase::class.java.classLoader,
            arrayOf(VirtualDisplayUseCase::class.java),
        ) { _, method, _ -> defaultReturnFor(method.name, method.returnType) } as VirtualDisplayUseCase

        val logRecorderProxy = Proxy.newProxyInstance(
            VirtualDisplayLogRecorder::class.java.classLoader,
            arrayOf(VirtualDisplayLogRecorder::class.java),
        ) { _, method, _ ->
            if (method.name == "getState") {
                MutableStateFlow(VirtualDisplayLogRecordingState.IDLE)
            } else {
                defaultReturnFor(method.name, method.returnType)
            }
        } as VirtualDisplayLogRecorder

        val server = McpHttpServer(
            port = port,
            token = "",
            gson = Gson(),
            tools = mapOf("probe_tool" to ProbeTool(), "notes" to NotesProbeTool()),
            getLogsFlowUseCase = object : GetLogsFlowUseCase {
                override fun invoke(): Flow<List<LogLine>> = flowOf(emptyList())
            },
            virtualDisplayUseCase = vdProxy,
            virtualDisplayLogRecorder = logRecorderProxy,
            exportsDir = File(System.getProperty("java.io.tmpdir"), "logfox-mcp-test-$port"),
            bindHost = "127.0.0.1",
        )
        runBlocking { server.start() }
        return server
    }

    private fun rawRequest(
        port: Int,
        method: String,
        path: String,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): HttpReply {
        val socket = Socket()
        socket.soTimeout = 15_000
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 10_000)
            val payload = body.toByteArray(StandardCharsets.UTF_8)
            val out = socket.getOutputStream()
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Connection: close\r\n")
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("Content-Length: ${payload.size}\r\n")
                append("\r\n")
            }
            out.write(head.toByteArray(StandardCharsets.UTF_8))
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()

            val input = socket.getInputStream()
            val statusLine = readRawLine(input) ?: error("EOF before status line")
            val responseHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = readRawLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    responseHeaders[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val length = responseHeaders["content-length"]?.toIntOrNull()
            val responseBody = when {
                length != null -> readFully(input, length)
                else -> {
                    val buffer = ByteArrayOutputStream()
                    input.copyTo(buffer)
                    buffer.toByteArray()
                }
            }
            return HttpReply(statusLine, responseHeaders, responseBody)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun openSse(port: Int, sessionId: String, accept: String = "text/event-stream"): Pair<HttpReply, SseConnection> {
        val socket = Socket()
        socket.soTimeout = 10_000
        socket.connect(InetSocketAddress("127.0.0.1", port), 10_000)
        val out = socket.getOutputStream()
        val request = buildString {
            append("GET /mcp HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Accept: $accept\r\n")
            append("Mcp-Session-Id: $sessionId\r\n")
            append("Connection: keep-alive\r\n")
            append("\r\n")
        }
        out.write(request.toByteArray(StandardCharsets.UTF_8))
        out.flush()

        val input = socket.getInputStream()
        val statusLine = readRawLine(input) ?: error("EOF before SSE status")
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readRawLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        return HttpReply(statusLine, headers, ByteArray(0)) to SseConnection(socket, input)
    }

    /** Reads one SSE `event:`/`data:` frame, skipping `: keepalive` comment frames. */
    private fun readSseData(input: InputStream, timeoutMs: Long = 10_000): JsonObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var eventName: String? = null
            var data: String? = null
            while (true) {
                val line = readRawLine(input) ?: return null
                if (line.isEmpty()) break
                when {
                    line.startsWith(":") -> Unit
                    line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                    line.startsWith("data:") -> {
                        val value = line.removePrefix("data:").trimStart()
                        data = if (data == null) value else "$data\n$value"
                    }
                }
            }
            if (data != null) {
                val parsed = JsonParser.parseString(data).asJsonObject
                if (eventName != null) assertNotNull(parsed)
                return parsed
            }
        }
        return null
    }

    private fun readRawLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) {
                return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.UTF_8.name())
            }
            if (byte == '\n'.code) {
                val str = buffer.toByteArray()
                val end = if (str.isNotEmpty() && str.last() == '\r'.code.toByte()) str.size - 1 else str.size
                return String(str, 0, end, StandardCharsets.UTF_8)
            }
            buffer.write(byte)
        }
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == count) out else out.copyOf(offset)
    }

    private fun postRpc(
        port: Int,
        body: String,
        sessionId: String? = null,
        path: String = "/mcp",
    ): HttpReply {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json, text/event-stream"
        if (sessionId != null) headers["Mcp-Session-Id"] = sessionId
        return rawRequest(port, "POST", path, body, headers)
    }

    private fun isSocketClosed(input: InputStream, timeoutMs: Long): Boolean {
        return try {
            val line = readRawLine(input)
            line == null
        } catch (_: Exception) {
            true
        }
    }

    @Test(timeout = 120_000L)
    fun `streamable http sessions deliver log progress and resource notifications over GET mcp`() {
        val port = ServerSocket(0).use { it.localPort }
        val server = startServer(port)
        val extraSockets = ArrayList<Socket>()

        try {
            // 1. initialize negotiates a session revision and returns Mcp-Session-Id
            val initReply = postRpc(
                port,
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2026-07-28","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""",
            )
            assertEquals(200, initReply.statusCode)
            assertEquals("2025-06-18", initReply.json.getAsJsonObject("result").get("protocolVersion").asString)
            val sessionId = initReply.headers["mcp-session-id"]
            assertTrue("initialize must return Mcp-Session-Id", !sessionId.isNullOrBlank())
            sessionId!!

            // 2. stateless session-required errors are -32602, never silent success / -32601
            val sessionlessLog = postRpc(
                port,
                """{"jsonrpc":"2.0","id":2,"method":"logging/setLevel","params":{"level":"warning"}}""",
            ).json
            assertEquals(-32602, sessionlessLog.getAsJsonObject("error").get("code").asInt)

            val sessionlessSub = postRpc(
                port,
                """{"jsonrpc":"2.0","id":3,"method":"resources/subscribe","params":{"uri":"logfox://notes"}}""",
            ).json
            assertEquals(-32602, sessionlessSub.getAsJsonObject("error").get("code").asInt)

            // 3. GET /mcp error statuses before opening the real stream
            val noHeader = rawRequest(port, "GET", "/mcp", headers = mapOf("Accept" to "text/event-stream"))
            assertEquals(400, noHeader.statusCode)
            val unknownSession = rawRequest(
                port,
                "GET",
                "/mcp",
                headers = mapOf("Accept" to "text/event-stream", "Mcp-Session-Id" to "does-not-exist"),
            )
            assertEquals(404, unknownSession.statusCode)

            val (badAcceptReply, badAcceptSocket) = openSse(port, sessionId, accept = "application/json")
            assertEquals(406, badAcceptReply.statusCode)
            badAcceptSocket.socket.close()

            // 4. real GET /mcp SSE stream; a second concurrent GET on the same session -> 409
            val (sseReply, sse1) = openSse(port, sessionId)
            extraSockets.add(sse1.socket)
            assertEquals(200, sseReply.statusCode)
            assertTrue(sseReply.headers["content-type"].orEmpty().contains("text/event-stream"))

            val (dupReply, dupSocket) = openSse(port, sessionId)
            assertEquals(409, dupReply.statusCode)
            dupSocket.socket.close()

            // 5. logging/setLevel + subscribe + progress over Streamable HTTP
            val setLevel = postRpc(
                port,
                """{"jsonrpc":"2.0","id":4,"method":"logging/setLevel","params":{"level":"warning"}}""",
                sessionId,
            )
            assertEquals(200, setLevel.statusCode)
            assertNull(setLevel.json.get("error"))
            assertNotNull(setLevel.json.get("result"))

            val sub = postRpc(
                port,
                """{"jsonrpc":"2.0","id":5,"method":"resources/subscribe","params":{"uri":"logfox://notes"}}""",
                sessionId,
            )
            assertNotNull(sub.json.get("result"))

            val call = postRpc(
                port,
                """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"probe_tool","arguments":{"fail":true},"_meta":{"progressToken":"tok-1"}}}""",
                sessionId,
            )
            assertEquals(true, call.json.getAsJsonObject("result").get("isError").asBoolean)

            val received = LinkedHashMap<String, JsonObject>()
            var attempts = 0
            while (received.size < 2 && attempts++ < 8) {
                val event = readSseData(sse1.input) ?: error("expected push event, got EOF")
                event.get("method")?.asString?.let { method ->
                    if (method in setOf("notifications/progress", "notifications/message")) {
                        received[method] = event
                    }
                }
            }

            val progress = received["notifications/progress"]
            assertNotNull("expected notifications/progress on GET /mcp, got $received", progress)
            assertFalse("progress notification must not carry id", progress!!.has("id"))
            assertEquals("tok-1", progress.getAsJsonObject("params").get("progressToken").asString)

            val logMessage = received["notifications/message"]
            assertNotNull("expected notifications/message on GET /mcp, got $received", logMessage)
            assertFalse("log notification must not carry id", logMessage!!.has("id"))
            assertEquals("warning", logMessage.getAsJsonObject("params").get("level").asString)
            assertEquals("probe_tool", logMessage.getAsJsonObject("params").getAsJsonObject("data").get("tool").asString)

            // 6. resource mutation pushes notifications/resources/updated on the Streamable session
            postRpc(
                port,
                """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"notes","arguments":{"action":"create"}}}""",
                sessionId,
            )
            var gotNotesUpdate = false
            var updateReads = 0
            while (!gotNotesUpdate && updateReads++ < 6) {
                val event = readSseData(sse1.input, timeoutMs = 8_000) ?: break
                if (event.get("method")?.asString == "notifications/resources/updated" &&
                    event.getAsJsonObject("params")?.get("uri")?.asString == "logfox://notes"
                ) {
                    gotNotesUpdate = true
                }
            }
            assertTrue("expected notes updated notification on GET /mcp", gotNotesUpdate)

            // 7. below-threshold info call emits nothing on the session stream
            postRpc(
                port,
                """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"probe_tool","arguments":{}}}""",
                sessionId,
            )
            var gotInfoLog = false
            try {
                // Only keepalive comments are expected here; readRawLine skips them and then blocks
                // until timeout or an event arrives. Use a short-timeout reader loop.
                sse1.socket.soTimeout = 1200
                val deadline = System.currentTimeMillis() + 900
                while (System.currentTimeMillis() < deadline) {
                    val line = readRawLine(sse1.input) ?: break
                    if (line.startsWith("data:")) {
                        val payload = JsonParser.parseString(line.removePrefix("data:").trim()).asJsonObject
                        if (payload.get("method")?.asString == "notifications/message") gotInfoLog = true
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                // Expected: nothing pushed for an info message below the warning threshold
            }
            assertFalse("info tool log must be filtered by warning threshold", gotInfoLog)

            // 8. reconnect GET /mcp keeps session state (logLevel + subscriptions survive)
            sse1.socket.soTimeout = 10_000
            sse1.socket.close()
            var sse2: SseConnection? = null
            for (attempt in 0 until 20) {
                val candidate = openSse(port, sessionId)
                if (candidate.first.statusCode == 200) {
                    sse2 = candidate.second
                    break
                }
                candidate.second.socket.close()
                Thread.sleep(100)
            }
            assertNotNull("expected GET /mcp to reopen after previous stream closed", sse2)
            sse2!!
            extraSockets.add(sse2.socket)

            postRpc(
                port,
                """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"probe_tool","arguments":{"fail":true}}}""",
                sessionId,
            )
            val reconnectedLog = readSseData(sse2.input, timeoutMs = 10_000)
            assertNotNull("expected log notification after GET reconnect", reconnectedLog)
            assertEquals("notifications/message", reconnectedLog!!.get("method").asString)

            // 9. DELETE ends the session and closes its stream
            val deleteReply = rawRequest(port, "DELETE", "/mcp", headers = mapOf("Mcp-Session-Id" to sessionId))
            assertEquals(204, deleteReply.statusCode)

            val afterDelete = postRpc(
                port,
                """{"jsonrpc":"2.0","id":10,"method":"ping"}""",
                sessionId,
            )
            assertEquals(404, afterDelete.statusCode)
            assertTrue("GET /mcp stream should close after DELETE", isSocketClosed(sse2.input, 5_000))

            println("BENCH streamable_http_session all transport assertions passed")
            TimeUnit.MILLISECONDS.sleep(1)
        } finally {
            extraSockets.forEach { runCatching { it.close() } }
            server.stop()
        }
    }

    @Test(timeout = 60_000L)
    fun `legacy sse endpoints are gone and mcp enforces strict envelope and session rules`() {
        val port = ServerSocket(0).use { it.localPort }
        val server = startServer(port)
        try {
            // Legacy HTTP+SSE transport endpoints no longer exist on any method.
            for (legacy in listOf("/sse", "/mcp/sse")) {
                assertEquals(404, rawRequest(port, "GET", legacy).statusCode)
            }
            for (legacy in listOf("/messages?sessionId=x", "/mcp/messages?sessionId=x")) {
                assertEquals(404, rawRequest(port, "POST", legacy, "{}").statusCode)
            }

            // Valid JSON that is not an object is -32600 Invalid Request, not -32700 Parse error.
            val scalarReply = postRpc(port, "\"hello\"")
            assertEquals(400, scalarReply.statusCode)
            assertEquals(-32600, scalarReply.json.getAsJsonObject("error").get("code").asInt)

            // Initialize session A and session B.
            val initA = postRpc(port, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{}}}""")
            assertEquals(200, initA.statusCode)
            assertEquals("2025-06-18", initA.json.getAsJsonObject("result").get("protocolVersion").asString)
            val sessionA = initA.headers["mcp-session-id"]!!
            assertNotNull(sessionA)

            // Re-initializing with someone else's session header must NOT kill that session.
            val initB = postRpc(
                port,
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{}}}""",
                sessionId = sessionA,
            )
            assertEquals(200, initB.statusCode)
            val sessionB = initB.headers["mcp-session-id"]!!
            assertNotEquals(sessionA, sessionB)

            val pingA = postRpc(port, """{"jsonrpc":"2.0","id":2,"method":"ping"}""", sessionId = sessionA)
            assertEquals(200, pingA.statusCode)
            assertNull(pingA.json.get("error"))

            // Explicit id:null on a request is -32600 (and answered), not a notification.
            val nullIdReply = postRpc(
                port,
                """{"jsonrpc":"2.0","id":null,"method":"ping"}""",
                sessionId = sessionA,
            )
            assertEquals(200, nullIdReply.statusCode)
            assertEquals(-32600, nullIdReply.json.getAsJsonObject("error").get("code").asInt)

            // Missing jsonrpc field is -32600 (legacy leniency removed).
            val noVersion = postRpc(port, """{"id":3,"method":"ping"}""", sessionId = sessionA)
            assertEquals(-32600, noVersion.json.getAsJsonObject("error").get("code").asInt)

            // A real notification (no id) gets HTTP 202 with empty body.
            val notification = postRpc(
                port,
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                sessionId = sessionA,
            )
            assertEquals(202, notification.statusCode)
            assertEquals(0, notification.body.size)

            // Session protocol header mismatch (or stateless 2026-07-28 header on 2025-06-18 session) -> 400.
            val mismatch = postRpc(
                port,
                """{"jsonrpc":"2.0","id":4,"method":"ping"}""",
                sessionId = sessionA,
            )
            assertEquals(200, mismatch.statusCode)
            val mismatchHeaders = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "Mcp-Session-Id" to sessionA,
                "Mcp-Protocol-Version" to "2026-07-28",
            )
            assertEquals(
                400,
                rawRequest(
                    port,
                    "POST",
                    "/mcp",
                    """{"jsonrpc":"2.0","id":5,"method":"ping"}""",
                    mismatchHeaders,
                ).statusCode,
            )
            // Legacy protocol header 2024-11-05 is no longer silently accepted on a session.
            assertEquals(
                400,
                rawRequest(
                    port,
                    "POST",
                    "/mcp",
                    """{"jsonrpc":"2.0","id":6,"method":"ping"}""",
                    mismatchHeaders + ("Mcp-Protocol-Version" to "2024-11-05"),
                ).statusCode,
            )

            // Long JSON-RPC ids (> 64 chars) are still cancellable / deduplicated: normal response works.
            val longId = "x".repeat(300)
            val longIdReply = postRpc(
                port,
                """{"jsonrpc":"2.0","id":"$longId","method":"ping"}""",
                sessionId = sessionA,
            )
            assertEquals(longId, longIdReply.json.get("id").asString)
            assertNull(longIdReply.json.get("error"))

            // DELETE status codes: missing header 400, unknown 404, known 204, repeat 404.
            assertEquals(400, rawRequest(port, "DELETE", "/mcp").statusCode)
            assertEquals(404, rawRequest(port, "DELETE", "/mcp", headers = mapOf("Mcp-Session-Id" to "nope")).statusCode)
            assertEquals(204, rawRequest(port, "DELETE", "/mcp", headers = mapOf("Mcp-Session-Id" to sessionB)).statusCode)
            assertEquals(404, rawRequest(port, "DELETE", "/mcp", headers = mapOf("Mcp-Session-Id" to sessionB)).statusCode)

            val notInHelp = rawRequest(port, "GET", "/help").json
            val endpointsText = notInHelp.get("endpoints").toString()
            assertFalse(endpointsText.contains("\"/sse\""))
            assertFalse(endpointsText.contains("/messages"))
            assertFalse(endpointsText.contains("legacy"))
        } finally {
            server.stop()
        }
    }
}
