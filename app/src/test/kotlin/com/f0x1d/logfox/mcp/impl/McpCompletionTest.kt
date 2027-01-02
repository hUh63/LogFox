package com.f0x1d.logfox.mcp.impl

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the 1.183 MCP hardening pass and prompt argument completion.
 *
 * The server entry points themselves live on McpHttpServer (Android / socket bound), so the
 * shape validators they call were pulled into pure functions and tested directly here.
 */
class McpCompletionTest {

    private fun paramsOf(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    @Test
    fun `non-object arguments are reported as invalid params instead of throwing`() {
        // Regression: JsonObject.getAsJsonObject("arguments") is a raw cast in Gson and throws
        // ClassCastException on a string, which used to escape to the outer handler as -32603
        try {
            paramsOf("""{"arguments":"abc"}""").getAsJsonObject("arguments")
            throw AssertionError("expected Gson getAsJsonObject to throw on a string")
        } catch (expected: ClassCastException) {
            // Documented Gson behaviour this validator protects us from
        }

        assertEquals(
            "Invalid params: arguments must be an object",
            nonObjectArgumentsError(paramsOf("""{"arguments":"abc"}""")),
        )
        assertEquals(
            "Invalid params: arguments must be an object",
            nonObjectArgumentsError(paramsOf("""{"arguments":[1,2]}""")),
        )
        assertEquals(
            "Invalid params: arguments must be an object",
            nonObjectArgumentsError(paramsOf("""{"arguments":5}""")),
        )
    }

    @Test
    fun `absent null or object arguments pass the shape check`() {
        assertNull(nonObjectArgumentsError(null))
        assertNull(nonObjectArgumentsError(paramsOf("{}")))
        assertNull(nonObjectArgumentsError(paramsOf("""{"arguments":null}""")))
        assertNull(nonObjectArgumentsError(paramsOf("""{"arguments":{}}""")))
    }

    @Test
    fun `non-object top-level params are reported instead of treated as empty`() {
        assertNull(nonObjectParamsError(paramsOf("{}")))
        assertNull(nonObjectParamsError(paramsOf("""{"params":null}""")))
        assertNull(nonObjectParamsError(paramsOf("""{"params":{"a":1}}""")))

        assertEquals("Invalid params: params must be an object", nonObjectParamsError(paramsOf("""{"params":"x"}""")))
        assertEquals("Invalid params: params must be an object", nonObjectParamsError(paramsOf("""{"params":[1]}""")))
    }

    private fun complete(json: String) =
        evaluateCompletionComplete(paramsOf(json), McpPrompts.ALL)

    @Test
    fun `level argument completes the full vocabulary on empty input`() {
        val result = complete(
            """{"ref":{"type":"ref/prompt","name":"investigate_logs"},"argument":{"name":"level","value":""}}""",
        )

        assertNull(result.error)
        assertEquals(listOf("V", "D", "I", "W", "E", "F", "A"), result.values)
        assertFalse(result.hasMore)
    }

    @Test
    fun `level completion filters case-insensitively by prefix`() {
        val lowercase = complete(
            """{"ref":{"type":"ref/prompt","name":"investigate_logs"},"argument":{"name":"level","value":"w"}}""",
        )
        assertEquals(listOf("W"), lowercase.values)

        val none = complete(
            """{"ref":{"type":"ref/prompt","name":"investigate_logs"},"argument":{"name":"level","value":"Z"}}""",
        )
        assertNull(none.error)
        assertTrue(none.values.isEmpty())
    }

    @Test
    fun `open-ended arguments return an empty completion rather than an error`() {
        val result = complete(
            """{"ref":{"type":"ref/prompt","name":"investigate_logs"},"argument":{"name":"focus","value":"cam"}}""",
        )

        assertNull(result.error)
        assertTrue(result.values.isEmpty())
        assertFalse(result.hasMore)
    }

    @Test
    fun `unsupported ref type unknown prompt and unknown argument are rejected`() {
        val unknownRefType = complete(
            """{"ref":{"type":"ref/unknown","name":"x"},"argument":{"name":"level","value":""}}""",
        )
        assertNotNull(unknownRefType.error)

        val unknownPrompt = complete(
            """{"ref":{"type":"ref/prompt","name":"no_such_prompt"},"argument":{"name":"level","value":""}}""",
        )
        assertNotNull(unknownPrompt.error)
        assertTrue(unknownPrompt.error!!.contains("diagnose_crash"))

        val unknownArgument = complete(
            """{"ref":{"type":"ref/prompt","name":"investigate_logs"},"argument":{"name":"bogus","value":""}}""",
        )
        assertNotNull(unknownArgument.error)
        assertTrue(unknownArgument.error!!.contains("focus"))

        assertNotNull(complete("""{"argument":{"name":"level","value":""}}""").error)
        assertNotNull(
            complete("""{"ref":{"type":"ref/prompt","name":"investigate_logs"}}""").error,
        )
    }

    @Test
    fun `completion result json has the spec shape`() {
        val json = completionResultJson(McpCompletionResult(values = listOf("W"), hasMore = false))

        val completion = json.getAsJsonObject("completion")
        assertEquals("W", completion.getAsJsonArray("values")[0].asString)
        assertEquals(false, completion.get("hasMore").asBoolean)
    }

    @Test
    fun `strict integer errors carry the field name so the callTool catch returns actionable text`() {
        val thrown = try {
            paramsOf("""{"count":"abc"}""").strictIntOrNull("count")
            null
        } catch (e: IllegalArgumentException) {
            e
        }

        assertNotNull(thrown)
        assertTrue(thrown!!.message!!.contains("count"))

        // What callTool now converts an IllegalArgumentException into: ToolResult.Error text
        val result = com.f0x1d.logfox.mcp.api.ToolResult.Error(
            thrown.message ?: "Invalid argument",
            badRequest = true,
        )
        assertTrue(result.badRequest)
        assertTrue(result.message.contains("count"))
    }

    @Test
    fun `ref resource completes resource uris by prefix`() {
        val uris = listOf("logfox://status", "logfox://buffer", "logfox://notes")

        val all = evaluateCompletionComplete(
            JsonParser.parseString(
                """{"ref":{"type":"ref/resource","uri":"logfox://"},"argument":{"name":"uri","value":""}}""",
            ).asJsonObject,
            McpPrompts.ALL,
            uris,
        )
        assertNull(all.error)
        assertEquals(uris, all.values)
        assertFalse(all.hasMore)

        val filtered = evaluateCompletionComplete(
            JsonParser.parseString(
                """{"ref":{"type":"ref/resource","uri":"logfox://"},"argument":{"name":"uri","value":"LOGFOX://buf"}}""",
            ).asJsonObject,
            McpPrompts.ALL,
            uris,
        )
        assertEquals(listOf("logfox://buffer"), filtered.values)

        val missingUri = evaluateCompletionComplete(
            JsonParser.parseString(
                """{"ref":{"type":"ref/resource"},"argument":{"name":"uri","value":""}}""",
            ).asJsonObject,
            McpPrompts.ALL,
            uris,
        )
        assertNotNull(missingUri.error)
    }
}
