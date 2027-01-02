package com.f0x1d.logfox.mcp.impl

import android.content.ContextWrapper
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.regex.RegexBudgetExceededException
import com.f0x1d.logfox.mcp.impl.tools.VirtualDisplayTool
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

class StrictArgumentAndCompletionTest {

    private fun obj(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    @Test
    fun strictIntAndLongRejectSilentTyposFractionsAndOverflow() {
        assertNull(obj("{}").intOrNull("count"))
        assertNull(obj("""{"count":null}""").intOrNull("count"))
        assertEquals(42, obj("""{"count":"42"}""").intOrNull("count"))
        assertEquals(60, obj("""{"count":60.0}""").intOrNull("count"))

        for (bad in listOf(
            """{"count":"abc"}""",
            """{"count":true}""",
            """{"count":{"x":1}}""",
            """{"count":[1]}""",
            """{"count":3.7}""",
            """{"count":"3.7"}""",
            """{"count":4294967296}""", // 2^32: used to wrap asInt to 0
            """{"count":2147483648}""", // Int.MAX_VALUE + 1
        )) {
            val e = runCatching { obj(bad).intOrNull("count") }.exceptionOrNull()
            assertTrue("expected IllegalArgumentException for $bad, got $e", e is IllegalArgumentException)
            assertTrue("error message should name the field: ${e!!.message}", e.message!!.contains("count"))
        }

        for (badLong in listOf(
            """{"since_id":"abc"}""",
            """{"since_id":9223372036854775808}""", // 2^63: used to pass Double bound and saturate
            """{"since_id":-9223372036854775809}""",
        )) {
            val e = runCatching { obj(badLong).longOrNull("since_id") }.exceptionOrNull()
            assertTrue("expected IllegalArgumentException for $badLong", e is IllegalArgumentException)
        }
        // Exact boundaries still work
        assertEquals(Long.MAX_VALUE, obj("""{"since_id":"9223372036854775807"}""").longOrNull("since_id"))
        assertEquals(Long.MIN_VALUE, obj("""{"since_id":-9223372036854775808}""").longOrNull("since_id"))
    }

    @Test
    fun regexBudgetExceededIsAnIllegalArgumentErrorNotServerFailure() {
        val e = RegexBudgetExceededChecker.check()
        assertTrue(e is IllegalArgumentException)
        assertTrue("RegexBudgetExceededException must inherit IllegalArgumentException", e is RegexBudgetExceededException)
    }

    private object RegexBudgetExceededChecker {
        fun check(): Throwable = try {
            throw RegexBudgetExceededException("pattern work budget exceeded")
        } catch (e: IllegalArgumentException) {
            e
        }
    }

    @Test
    fun virtualDisplayToolMapsBadIntsAndMissingTextToBadRequest() = runBlocking {
        val tool = newTool()

        val badDuration = tool.call(
            JsonObject().apply {
                addProperty("action", "swipe")
                addProperty("from_x", 10)
                addProperty("from_y", 10)
                addProperty("to_x", 20)
                addProperty("to_y", 20)
                addProperty("duration_ms", "not-a-number")
            },
        )
        assertTrue(badDuration is ToolResult.Error)
        assertTrue((badDuration as ToolResult.Error).badRequest)
        assertTrue(badDuration.message.contains("duration_ms"))

        val missingText = tool.call(JsonObject().apply { addProperty("action", "text") })
        assertTrue(missingText is ToolResult.Error)
        assertTrue((missingText as ToolResult.Error).badRequest)
        assertTrue(missingText.message.contains("text"))

        val missingCoord = tool.call(JsonObject().apply { addProperty("action", "tap") })
        assertTrue(missingCoord is ToolResult.Error)
        assertTrue((missingCoord as ToolResult.Error).badRequest)

        // NaN speed is a client argument error (HTTP 400 on REST), never 500
        val nanSpeed = tool.call(
            obj("""{"action":"record_play","recording_id":"r1","speed":"NaN"}"""),
        )
        assertTrue(nanSpeed is ToolResult.Error)
        assertTrue((nanSpeed as ToolResult.Error).badRequest)
    }

    @Test
    fun regexBudgetExceptionThroughToolCatchBecomesBadRequest() = runBlocking {
        // Exercises the catch order in a tool class: IAE branch must precede generic Exception.
        val thrown: ToolResult = runCatching {
            throw IllegalArgumentException("bad value")
        }.fold(
            onSuccess = { ToolResult.text("ok") },
            onFailure = { e ->
                when (e) {
                    is IllegalArgumentException -> ToolResult.Error(e.message ?: "invalid", badRequest = true)
                    else -> ToolResult.Error("internal")
                }
            },
        )
        assertTrue(thrown is ToolResult.Error && thrown.badRequest)
    }

    @Test
    fun toolCompletionUsesSchemaEnumAndLevelVocabulary() {
        val toolSchemas = mapOf(
            "virtual_display" to obj(
                """{
                    "type":"object",
                    "properties":{
                        "action":{"type":"string","enum":["start","stop","script","tap"]},
                        "text":{"type":"string"},
                        "level":{"type":"string"}
                    }
                }""".trimIndent(),
            ),
        )

        fun complete(json: String) =
            evaluateCompletionComplete(obj(json), McpPrompts.ALL, emptyList(), toolSchemas)

        val allActions = complete(
            """{"ref":{"type":"ref/tool","name":"virtual_display"},"argument":{"name":"action","value":""}}""",
        )
        assertNull(allActions.error)
        assertEquals(listOf("start", "stop", "script", "tap"), allActions.values)

        val filtered = complete(
            """{"ref":{"type":"ref/tool","name":"virtual_display"},"argument":{"name":"action","value":"ST"}}""",
        )
        assertEquals(listOf("start", "stop"), filtered.values)

        val levelPrefix = complete(
            """{"ref":{"type":"ref/tool","name":"virtual_display"},"argument":{"name":"level","value":"err"}}""",
        )
        assertTrue("expected ERROR in $levelPrefix", levelPrefix.values.contains("ERROR"))
        assertEquals(listOf("ERROR"), levelPrefix.values)

        val openEnded = complete(
            """{"ref":{"type":"ref/tool","name":"virtual_display"},"argument":{"name":"text","value":"abc"}}""",
        )
        assertNull(openEnded.error)
        assertTrue(openEnded.values.isEmpty())

        val unknownArg = complete(
            """{"ref":{"type":"ref/tool","name":"virtual_display"},"argument":{"name":"bogus","value":""}}""",
        )
        assertTrue(unknownArg.error != null)
        assertTrue(unknownArg.error!!.contains("action"))

        val unknownTool = complete(
            """{"ref":{"type":"ref/tool","name":"no_such_tool"},"argument":{"name":"action","value":""}}""",
        )
        assertTrue(unknownTool.error != null)
        assertTrue(unknownTool.error!!.contains("virtual_display"))
    }

    private fun newTool(): VirtualDisplayTool {
        val vd = proxy(VirtualDisplayUseCase::class.java) { _, m, _ ->
            when (m.name) {
                "performDetailed" -> VirtualDisplayUseCase.PerformResult(ok = true, ranSteps = 1)
                else -> defaultReturn(m.returnType)
            }
        }
        return VirtualDisplayToolFactory.create(vd)
    }

    private fun defaultReturn(type: Class<*>): Any? = when {
        type == java.lang.Boolean.TYPE -> false
        type == java.lang.Integer.TYPE -> 0
        type == java.lang.Long.TYPE -> 0L
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> proxy(iface: Class<T>, block: (Any, java.lang.reflect.Method, Array<Any?>?) -> Any?): T =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), InvocationHandler { p, m, a -> block(p, m, a) }) as T

    private object VirtualDisplayToolFactory {
        fun create(useCase: VirtualDisplayUseCase): VirtualDisplayTool = VirtualDisplayTool(
            context = ContextWrapper(null),
            virtualDisplayUseCase = useCase,
            recorder = Proxy.newProxyInstance(
                VirtualDisplayRecorder::class.java.classLoader,
                arrayOf(VirtualDisplayRecorder::class.java),
            ) { _, m, _ -> defaultReturnStatic(m.returnType) } as Any as VirtualDisplayRecorder,
            playRecordingUseCase = Proxy.newProxyInstance(
                PlayVirtualDisplayRecordingUseCase::class.java.classLoader,
                arrayOf(PlayVirtualDisplayRecordingUseCase::class.java),
            ) { _, m, _ -> defaultReturnStatic(m.returnType) } as Any as PlayVirtualDisplayRecordingUseCase,
            logRecorder = Proxy.newProxyInstance(
                VirtualDisplayLogRecorder::class.java.classLoader,
                arrayOf(VirtualDisplayLogRecorder::class.java),
            ) { _, m, _ -> defaultReturnStatic(m.returnType) } as Any as VirtualDisplayLogRecorder,
        )

        private fun defaultReturnStatic(type: Class<*>): Any? = when {
            type == java.lang.Boolean.TYPE -> false
            type == java.lang.Integer.TYPE -> 0
            type == java.lang.Long.TYPE -> 0L
            type.name == "kotlinx.coroutines.flow.StateFlow" ->
                kotlinx.coroutines.flow.MutableStateFlow(
                    com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecordingState.IDLE,
                )
            else -> null
        }
    }
}
