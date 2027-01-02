package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpLoggingTest {

    @Test
    fun `setLevel requires a valid lowercase rfc5424 level string`() {
        assertNotNull(loggingSetLevelError(null))
        assertNotNull(loggingSetLevelError(JsonObject()))
        assertNotNull(loggingSetLevelError(JsonParser.parseString("""{"level":null}""").asJsonObject))
        assertNotNull(loggingSetLevelError(JsonParser.parseString("""{"level":3}""").asJsonObject))
        assertNotNull(loggingSetLevelError(JsonParser.parseString("""{"level":"INFO"}""").asJsonObject))
        assertNotNull(loggingSetLevelError(JsonParser.parseString("""{"level":"verbose"}""").asJsonObject))

        MCP_LOG_LEVELS.forEach { level ->
            assertNull("level $level must be accepted", loggingSetLevelError(JsonObject().apply { addProperty("level", level) }))
        }
        assertEquals(8, MCP_LOG_LEVELS.size)
    }

    @Test
    fun `messages below the session threshold are filtered out and unset sessions receive nothing`() {
        assertFalse(shouldSendMcpLog(null, "emergency"))
        assertFalse(shouldSendMcpLog("invalid", "error"))

        assertTrue(shouldSendMcpLog("debug", "debug"))
        assertTrue(shouldSendMcpLog("debug", "emergency"))

        assertFalse(shouldSendMcpLog("info", "debug"))
        assertTrue(shouldSendMcpLog("info", "info"))

        assertFalse(shouldSendMcpLog("warning", "info"))
        assertTrue(shouldSendMcpLog("warning", "warning"))
        assertTrue(shouldSendMcpLog("warning", "error"))

        assertFalse(shouldSendMcpLog("error", "warning"))
        assertTrue(shouldSendMcpLog("error", "critical"))
    }

    @Test
    fun `log notification is a bare notification with level logger and data`() {
        val data = JsonObject().apply { addProperty("tool", "logs") }
        val json = loggingNotificationJson("warning", "logfox.mcp.tools", data)

        assertFalse(json.has("id"))
        assertEquals("2.0", json.get("jsonrpc").asString)
        assertEquals("notifications/message", json.get("method").asString)

        val params = json.getAsJsonObject("params")
        assertEquals("warning", params.get("level").asString)
        assertEquals("logfox.mcp.tools", params.get("logger").asString)
        assertEquals("logs", params.getAsJsonObject("data").get("tool").asString)
    }

    @Test
    fun `queue budget refusal is sent for responses only never for notifications`() {
        val response = JsonParser.parseString("""{"jsonrpc":"2.0","id":7,"result":{}}""").asJsonObject
        val nullIdResponse = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            add("id", JsonNull.INSTANCE)
            addProperty("result", "x")
        }
        val notification = resourceUpdatedNotification("logfox://buffer")
        val logNotification = loggingNotificationJson("info", "logger", JsonObject())

        assertTrue(shouldSendQueueBudgetRefusal(response))
        assertTrue(shouldSendQueueBudgetRefusal(nullIdResponse))
        assertFalse(shouldSendQueueBudgetRefusal(notification))
        assertFalse(shouldSendQueueBudgetRefusal(logNotification))
    }
}
