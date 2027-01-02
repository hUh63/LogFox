package com.f0x1d.logfox.mcp.impl

import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecording
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.mcp.api.McpProtocol
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpStreamableSessionTest {

    @Test
    fun `initialize only negotiates the current session revision`() {
        assertEquals("2025-06-18", McpProtocol.negotiateSessionVersion("2025-06-18"))

        // Legacy session revisions and the stateless revision are not echoed back.
        assertEquals("2025-06-18", McpProtocol.negotiateSessionVersion("2025-03-26"))
        assertEquals("2025-06-18", McpProtocol.negotiateSessionVersion("2024-11-05"))
        assertEquals("2025-06-18", McpProtocol.negotiateSessionVersion("2026-07-28"))
        assertEquals("2025-06-18", McpProtocol.negotiateSessionVersion("2099-01-01"))
        assertEquals("2025-06-18", McpProtocol.negotiateSessionVersion(null))

        assertEquals(listOf("2026-07-28", "2025-06-18"), McpProtocol.SUPPORTED_VERSIONS)
        assertEquals("streamable-http (/mcp)", McpProtocol.TRANSPORT_DESCRIPTION)
    }

    @Test
    fun `GET mcp admission distinguishes 400 404 406 409 and accept`() {
        assertEquals("400 Bad Request", streamableGetRejection(null, true, null, false)?.status)
        assertEquals("400 Bad Request", streamableGetRejection(" ", true, null, false)?.status)
        assertEquals("404 Not Found", streamableGetRejection("s", false, null, false)?.status)
        assertEquals(
            "406 Not Acceptable",
            streamableGetRejection("s", true, "application/json", false)?.status,
        )
        assertEquals(
            "409 Conflict",
            streamableGetRejection("s", true, "text/event-stream", true)?.status,
        )

        assertNull(streamableGetRejection("s", true, null, false))
        assertNull(streamableGetRejection("s", true, "text/event-stream", false))
        assertNull(streamableGetRejection("s", true, "application/json, */*;q=0.8", false))
        assertFalse(isEventStreamAcceptHeader("application/json"))
        assertTrue(isEventStreamAcceptHeader("TEXT/EVENT-STREAM; charset=utf-8"))
    }

    @Test
    fun `session required errors use -32602 rather than method-not-found`() {
        assertEquals(-32602, SESSION_REQUIRED_ERROR_CODE)
        assertTrue(LOGGING_SESSION_REQUIRED_MESSAGE.contains("Mcp-Session-Id"))
        assertTrue(SUBSCRIBE_SESSION_REQUIRED_MESSAGE.contains("Mcp-Session-Id"))
        assertTrue(UNSUBSCRIBE_SESSION_REQUIRED_MESSAGE.contains("Mcp-Session-Id"))
    }

    @Test
    fun `wrapper errors never answer notifications or null ids`() {
        val notification = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            addProperty("method", "tools/call")
        }
        val nullId = notification.deepCopy().apply { add("id", JsonNull.INSTANCE) }

        assertNull(jsonRpcRequestErrorOrNull(notification, -32603, "Request timed out"))
        assertNull(jsonRpcRequestErrorOrNull(nullId, -32000, "Server busy"))

        val stringId = notification.deepCopy().apply { addProperty("id", "req-7") }
        val error = jsonRpcRequestErrorOrNull(stringId, -32603, "boom")
        assertNotNull(error)
        assertEquals("req-7", error!!.get("id").asString)
        assertEquals(-32603, error.getAsJsonObject("error").get("code").asInt)
    }

    @Test
    fun `script parseDetailed reports exact 1-based invalid lines and keeps valid steps`() {
        val script = """
            # comment line

            tap 10 20
            swip 1 2 3 4
              wait not-a-number
            key BACK
        """.trimIndent()

        val report = VirtualDisplayScript.parseDetailed(script)
        assertEquals(
            listOf(VirtualDisplayAction.Tap(10, 20), VirtualDisplayAction.Key("BACK")),
            report.actions,
        )
        assertEquals(listOf(4, 5), report.invalidLines.map { it.lineNumber })
        assertEquals("swip 1 2 3 4", report.invalidLines[0].content)
        assertEquals("wait not-a-number", report.invalidLines[1].content)

        // Compatibility: parse() still returns only the runnable steps
        assertEquals(report.actions, VirtualDisplayScript.parse(script))

        val onlyInvalid = VirtualDisplayScript.parseDetailed("nope 1 2")
        assertTrue(onlyInvalid.actions.isEmpty())
        assertEquals(1, onlyInvalid.invalidLines.size)
    }

    @Test
    fun `replay speed validation rejects NaN and infinity`() {
        assertTrue(VirtualDisplayRecording.isValidSpeed(1f))
        assertTrue(VirtualDisplayRecording.isValidSpeed(0.5f))

        assertFalse(VirtualDisplayRecording.isValidSpeed(0f))
        assertFalse(VirtualDisplayRecording.isValidSpeed(-1f))
        assertFalse(VirtualDisplayRecording.isValidSpeed(Float.NaN))
        assertFalse(VirtualDisplayRecording.isValidSpeed(Float.POSITIVE_INFINITY))
        assertFalse(VirtualDisplayRecording.isValidSpeed(Float.NEGATIVE_INFINITY))
    }
}
