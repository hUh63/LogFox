package com.f0x1d.logfox.mcp.impl

import com.f0x1d.logfox.mcp.impl.mcpUtf8Length
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for the MCP wire layer, in particular the 1.161 `parsedJson` failure:
 * `HttpRequest.readRequestInner` built a head-only request with an empty body and filled in
 * the body later with `copy(body = ...)`, which carried over a `Lazy` that had captured the
 * empty string. No CI test caught it and every POST /mcp, /messages and /tools/{name}/call
 * answered "Invalid JSON" until 1.168.
 */
class McpWireTest {

    @Test
    fun `head-only request withBody parses the real body`() {
        val head = McpRequest(
            method = "POST",
            path = "/mcp",
            query = emptyMap(),
            body = "",
        )

        assertNull(head.parsedJson.value.value)

        val payload = """{"jsonrpc":"2.0","id":1,"method":"tools/call"}"""
        val withBody = head.withBody(payload)

        assertEquals(payload, withBody.body)
        assertNotNull(withBody.parsedJson.value.value)
        assertEquals("tools/call", withBody.parsedJson.value.value?.stringOrNull("method"))
    }

    @Test
    fun `copy of body without refreshing lazy documents the regression`() {
        val head = McpRequest(method = "POST", path = "/mcp", query = emptyMap(), body = "")
        val naiveCopy = head.copy(body = """{"method":"tools/call"}""")

        // A Lazy default argument is captured when the instance is constructed, NOT re-evaluated
        // by data-class copy(). Any future caller that builds a request this way fails here.
        assertNull(naiveCopy.parsedJson.value.value)
    }

    @Test
    fun `parseMcpJsonBody handles valid invalid non-object and deeply nested bodies`() {
        val ok = parseMcpJsonBody("""{"action":"read","count":10}""")
        assertFalse(ok.tooDeep)
        assertEquals("read", ok.value?.stringOrNull("action"))

        val broken = parseMcpJsonBody("""{"action":""")
        assertFalse(broken.tooDeep)
        assertNull(broken.value)

        val array = parseMcpJsonBody("[1,2,3]")
        assertFalse(array.tooDeep)
        assertNull(array.value)

        val deep = "{".repeat(70) + "}".repeat(70)
        val tooDeep = parseMcpJsonBody(deep, maxDepth = 64)
        assertTrue(tooDeep.tooDeep)
        assertNull(tooDeep.value)
    }

    @Test
    fun `nesting guard ignores braces and escaped quotes inside strings`() {
        val text = """{"text":"a { b [ c \"} not nesting"}"""
        assertFalse(mcpJsonNestingTooDeep(text, maxDepth = 4))
        assertTrue(mcpJsonNestingTooDeep("""{"a":{"b":{"c":1}}}""", maxDepth = 2))
    }

    @Test
    fun `relative span_ms quantises the lower bound for a stable scan cache key`() {
        val params = JsonObject().apply { addProperty("span_ms", 60_000) }
        val bucket = (60_000L / 32).coerceIn(1L, 1_000L)

        val first = params.parseTimeRange().first
        val second = params.parseTimeRange().first

        assertNotNull(first)
        assertNotNull(second)
        assertEquals("from=$first bucket=$bucket", 0L, first!! % bucket)
        assertEquals("from=$second bucket=$bucket", 0L, second!! % bucket)
        assertTrue(kotlin.math.abs(first - second) <= bucket)
        assertTrue(first <= System.currentTimeMillis() - 60_000)

        val explicit = JsonObject().apply { addProperty("from_ms", 1_700_000_000_123L) }
        assertEquals(1_700_000_000_123L, explicit.parseTimeRange().first)
    }

    @Test
    fun `content-length accepts only decimal digits`() {
        assertEquals(0L, McpHttpServer.parseContentLengthHeader("0"))
        assertEquals(4096L, McpHttpServer.parseContentLengthHeader("4096"))
        assertNull(McpHttpServer.parseContentLengthHeader(null))
        assertNull(McpHttpServer.parseContentLengthHeader(""))
        assertNull(McpHttpServer.parseContentLengthHeader("+42"))
        assertNull(McpHttpServer.parseContentLengthHeader("-0"))
        assertNull(McpHttpServer.parseContentLengthHeader("42, 42"))
        assertNull(McpHttpServer.parseContentLengthHeader("999999999999999999999999"))
    }

    @Test
    fun `connection options are matched as whole tokens`() {
        assertEquals(listOf("close"), McpHttpServer.parseConnectionTokens("Close"))
        assertEquals(listOf("keep-alive", "upgrade"), McpHttpServer.parseConnectionTokens(" keep-alive , Upgrade "))
        assertEquals(listOf("closer"), McpHttpServer.parseConnectionTokens("closer"))
        assertEquals(listOf("not-keep-alive"), McpHttpServer.parseConnectionTokens("not-keep-alive"))
        assertEquals(emptyList<String>(), McpHttpServer.parseConnectionTokens(null))
    }

    @Test
    fun `utf8Length counts surrogate pairs as four bytes`() {
        val emoji = "\uD83D\uDE00"
        assertEquals(4, mcpUtf8Length(emoji))
        assertEquals(1, mcpUtf8Length("a"))
        assertEquals(3, mcpUtf8Length("中"))
        assertEquals(8, mcpUtf8Length("a$emoji" + "中"))
    }

    @Test
    fun `resource update notification is a bare JSON-RPC notification with the uri`() {
        val notification = resourceUpdatedNotification("logfox://buffer")

        assertEquals("2.0", notification.get("jsonrpc").asString)
        assertEquals("notifications/resources/updated", notification.get("method").asString)

        // Notifications must NOT carry an id - a client would treat it as a request
        assertNull(notification.get("id"))

        assertEquals("logfox://buffer", notification.getAsJsonObject("params").get("uri").asString)
    }
}
