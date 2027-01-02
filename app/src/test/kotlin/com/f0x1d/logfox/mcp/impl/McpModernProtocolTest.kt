package com.f0x1d.logfox.mcp.impl

import com.f0x1d.logfox.mcp.api.McpProtocol
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpModernProtocolTest {

    @Test
    fun `registry LRU touch evicts least recently used and closes it`() {
        val registry = McpSessionRegistry(maxSessions = 2)
        val first = registry.create(McpProtocol.SESSION_VERSION)
        val second = registry.create(McpProtocol.SESSION_VERSION)

        // Touch first so second becomes the least recently used.
        assertEquals(first.id, registry.find(first.id)?.id)
        assertFalse(first.isClosed)

        val third = registry.create(McpProtocol.SESSION_VERSION)
        assertEquals(2, registry.size)
        assertTrue("untouched session must be evicted", second.isClosed)
        assertTrue("touched session must survive", !first.isClosed)
        assertTrue(third.id.isNotBlank() && !third.isClosed)

        assertNull(registry.find(second.id))
        assertNotNull(registry.find(first.id))
        assertFalse(registry.remove(second.id))
        assertTrue(registry.remove(first.id))
        assertFalse(registry.remove(first.id))
        assertEquals(1, registry.size)

        registry.clear()
        assertTrue(third.isClosed)
        assertEquals(0, registry.size)
    }

    @Test
    fun `session offer enforces exact utf8 byte budget and slot cap and drops cleanly`() {
        val session = McpSession("s1", McpProtocol.SESSION_VERSION)

        assertTrue(session.offer("界".toByteArray(Charsets.UTF_8)))
        val queued = session.channel.tryReceive().getOrNull()
        assertNotNull(queued)
        assertEquals(3, queued!!.payload.size)
        assertEquals("界", String(queued.payload, Charsets.UTF_8))
        session.release(queued.payload.size)

        // Filling the byte budget blocks further allocations until space is released.
        val big = ByteArray(McpSession.SESSION_QUEUE_MAX_BYTES)
        assertTrue(session.offer(big))
        assertFalse(session.offer(byteArrayOf(2)))
        val drained = session.channel.tryReceive().getOrNull()
        assertNotNull(drained)
        session.release(drained!!.payload.size)
        assertTrue(session.offer(byteArrayOf(3)))
        session.channel.tryReceive().getOrNull()?.let { session.release(it.payload.size) }

        // Slot capacity is also bounded (and smaller than byte capacity for tiny messages).
        repeat(McpSession.SESSION_QUEUE_MAX_MESSAGES) {
            assertTrue(session.offer(byteArrayOf(7)))
        }
        assertFalse(session.offer(byteArrayOf(9)))

        session.close()
        session.close()
        assertTrue(session.isClosed)
        assertFalse(session.offer(byteArrayOf(1)))
    }

    @Test
    fun `envelope validator distinguishes valid notifications from explicit null ids and legacy omissions`() {
        val notification = JsonParser.parseString(
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
        ).asJsonObject
        assertNull(jsonRpcEnvelopeError(notification))

        val missingJsonrpc = JsonParser.parseString("""{"id":1,"method":"ping"}""").asJsonObject
        assertEquals(-32600, jsonRpcEnvelopeError(missingJsonrpc)?.code)
        assertEquals(true, jsonRpcEnvelopeError(missingJsonrpc)?.respond)

        val nullId = JsonParser.parseString(
            """{"jsonrpc":"2.0","id":null,"method":"ping"}""",
        ).asJsonObject
        val nullIdError = jsonRpcEnvelopeError(nullId)
        assertEquals(-32600, nullIdError?.code)
        assertEquals(true, nullIdError?.respond)

        val badNotification = JsonParser.parseString(
            """{"jsonrpc":"2.0","method":42}""",
        ).asJsonObject
        assertEquals(false, jsonRpcEnvelopeError(badNotification)?.respond)

        val boolId = JsonParser.parseString(
            """{"jsonrpc":"2.0","id":true,"method":"ping"}""",
        ).asJsonObject
        assertEquals(-32600, jsonRpcEnvelopeError(boolId)?.code)
    }

    @Test
    fun requestKeySeparatesTypesAndHashesLongIds() {
        val num = jsonRpcRequestKey("scope", JsonPrimitive(1))
        val str = jsonRpcRequestKey("scope", JsonPrimitive("1"))
        assertNotEquals(num, str)
        assertNotNull(num)

        val rawA = "a".repeat(500)
        val rawB = "b".repeat(500)
        val keyA = jsonRpcRequestKey("scope", JsonPrimitive(rawA))
        assertEquals(keyA, jsonRpcRequestKey("scope", JsonPrimitive(rawA)))
        assertNotEquals(keyA, jsonRpcRequestKey("scope", JsonPrimitive(rawB)))
        assertTrue(keyA!!.length < 120)
        assertNotEquals(keyA, jsonRpcRequestKey("other-scope", JsonPrimitive(rawA)))
    }

    @Test
    fun protocolVersionConflictChecksMetaHeaderAndSessionRevision() {
        assertNull(mcpProtocolVersionConflict(McpProtocol.SESSION_VERSION, null, null))
        assertNull(
            mcpProtocolVersionConflict(
                McpProtocol.SESSION_VERSION,
                McpProtocol.SESSION_VERSION,
                null,
            ),
        )
        assertNotNull(mcpProtocolVersionConflict(McpProtocol.SESSION_VERSION, "2026-07-28", null))
        assertNotNull(mcpProtocolVersionConflict(McpProtocol.SESSION_VERSION, null, "2026-07-28"))
        assertNotNull(mcpProtocolVersionConflict(null, McpProtocol.SESSION_VERSION, "2026-07-28"))
    }

    @Test
    fun parseMcpJsonBodyFlagsValidNonObjectSeparatelyFromParseErrors() {
        val obj = parseMcpJsonBody("""{"a":1}""")
        assertNotNull(obj.value)
        assertFalse(obj.nonObject)

        val array = parseMcpJsonBody("[1,2,3]")
        assertNull(array.value)
        assertTrue(array.nonObject)
        assertFalse(array.tooDeep)

        val scalar = parseMcpJsonBody("\"hello\"")
        assertNull(scalar.value)
        assertTrue(scalar.nonObject)

        val broken = parseMcpJsonBody("{broken")
        assertNull(broken.value)
        assertFalse(broken.nonObject)
    }
}
