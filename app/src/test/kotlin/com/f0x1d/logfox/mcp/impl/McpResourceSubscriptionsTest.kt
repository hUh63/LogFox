package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpResourceSubscriptionsTest {

    @Test
    fun `only resources with real change events are subscribable`() {
        assertTrue(isSubscribableResourceUri(SUBSCRIBABLE_URI_BUFFER))
        assertTrue(isSubscribableResourceUri(SUBSCRIBABLE_URI_NOTES))
        assertTrue(isSubscribableResourceUri(SUBSCRIBABLE_URI_VIRTUAL_DISPLAY))

        assertFalse(isSubscribableResourceUri("logfox://status"))
        assertFalse(isSubscribableResourceUri("logfox://buffer/other"))
        assertFalse(isSubscribableResourceUri(""))
        assertFalse(isSubscribableResourceUri(null))
    }

    @Test
    fun `notes read actions never invalidate the resource cache`() {
        for (action in listOf("list", "get", "search", "list_lines", "get_line", "GET", " List ", "unknown")) {
            val args = JsonObject().apply { addProperty("action", action) }
            assertFalse("action '$action' must not invalidate", isNotesMutationArguments(args))
        }

        assertFalse(isNotesMutationArguments(null))
        assertFalse(isNotesMutationArguments(JsonObject()))
        assertFalse(isNotesMutationArguments(JsonParser.parseString("""{"action":null}""").asJsonObject))
    }

    @Test
    fun `notes mutating actions are recognised with the same normalisation as NotesTool`() {
        for (action in listOf("create", "update", "delete", "CREATE", " Delete ", "UpDaTe")) {
            val args = JsonObject().apply { addProperty("action", action) }
            assertTrue("action '$action' must invalidate", isNotesMutationArguments(args))
        }

        // Non-string action: conservative true (NotesTool rejects it with an error result,
        // which afterToolCallResourceCaches ignores because result is not ToolResult.Value)
        assertTrue(isNotesMutationArguments(JsonParser.parseString("""{"action":123}""").asJsonObject))
    }

    @Test
    fun `resource update notifications carry the subscribed uri and no id`() {
        for (uri in listOf(SUBSCRIBABLE_URI_NOTES, SUBSCRIBABLE_URI_VIRTUAL_DISPLAY)) {
            val n = resourceUpdatedNotification(uri)
            assertFalse(n.has("id"))
            assertEquals("notifications/resources/updated", n.get("method").asString)
            assertEquals(uri, n.getAsJsonObject("params").get("uri").asString)
        }
    }
}
