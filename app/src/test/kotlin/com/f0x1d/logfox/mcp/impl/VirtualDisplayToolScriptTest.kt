package com.f0x1d.logfox.mcp.impl

import android.content.ContextWrapper
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecording
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayScript
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.tools.VirtualDisplayTool
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

class VirtualDisplayToolScriptTest {

    @Test
    fun parseDetailedReportsLineNumbersAndKeepsValidSteps() {
        val script = """
            # comment line

            tap 10 20
            bogus_command a b c
            wait 50
            key
        """.trimIndent()

        val report = VirtualDisplayScript.parseDetailed(script)
        assertEquals(2, report.actions.size)
        assertEquals(listOf(4, 6), report.invalidLines.map { it.lineNumber })
        assertEquals("bogus_command a b c", report.invalidLines[0].content)
        // parse() stays consistent with parseDetailed()
        assertEquals(report.actions, VirtualDisplayScript.parse(script))
    }

    @Test
    fun speedValidationRejectsNonFiniteAndNonPositive() {
        assertFalse(VirtualDisplayRecording.isValidSpeed(Float.NaN))
        assertFalse(VirtualDisplayRecording.isValidSpeed(Float.POSITIVE_INFINITY))
        assertFalse(VirtualDisplayRecording.isValidSpeed(Float.NEGATIVE_INFINITY))
        assertFalse(VirtualDisplayRecording.isValidSpeed(0f))
        assertFalse(VirtualDisplayRecording.isValidSpeed(-1f))
        assertTrue(VirtualDisplayRecording.isValidSpeed(0.25f))
        assertTrue(VirtualDisplayRecording.isValidSpeed(1f))
        assertTrue(VirtualDisplayRecording.isValidSpeed(4f))
    }

    @Test
    fun scriptActionReportsSkippedInvalidLines() = runBlocking {
        val performed = mutableListOf<List<VirtualDisplayAction>>()
        val useCase = proxy(VirtualDisplayUseCase::class.java) { _, method, args ->
            if (method.name == "performDetailed") {
                @Suppress("UNCHECKED_CAST")
                val steps = args!![0] as List<VirtualDisplayAction>
                performed.add(steps)
                VirtualDisplayUseCase.PerformResult(ok = true, ranSteps = steps.size)
            } else {
                defaultValue(method.returnType)
            }
        }
        val tool = newTool(useCase)

        // Only invalid lines: error names the skipped line numbers and runs nothing
        val allBad = tool.call(
            JsonObject().apply {
                addProperty("action", "script")
                addProperty("script", "nope 1 2\nunknown 3")
            },
        )
        assertTrue(allBad is ToolResult.Error)
        assertTrue((allBad as ToolResult.Error).message.contains("1, 2"))
        assertTrue(performed.isEmpty())

        // Mixed script: valid steps run, invalid ones reported in text + structured data
        val mixed = tool.call(
            JsonObject().apply {
                addProperty("action", "script")
                addProperty("script", "# header\ntap 5 5\nbad line here\nwait 10")
            },
        ) as ToolResult.Value
        assertEquals(1, performed.size)
        assertEquals(2, performed[0].size)
        val structured = mixed.structured!!.asJsonObject
        assertEquals(1, structured.get("invalid_script_lines").asInt)
        assertEquals(3, structured.getAsJsonArray("invalid_script_line_numbers")[0].asInt)
        val text = mixed.content.mapNotNull { it.text }.joinToString(" ")
        assertTrue(text.contains("ignored 1 invalid script line"))
    }

    @Test
    fun recordSaveReportsInvalidLinesAndNaNSpeedRejectedBeforePlaying() = runBlocking {
        var savedSteps: List<VirtualDisplayAction>? = null
        val recorder = proxy(VirtualDisplayRecorder::class.java) { _, method, args ->
            if (method.name == "save") {
                @Suppress("UNCHECKED_CAST")
                val actions = args!![1] as List<VirtualDisplayAction>
                savedSteps = actions
                VirtualDisplayRecording("id-1", "demo", 1L, actions)
            } else {
                defaultValue(method.returnType)
            }
        }
        val tool = newTool(
            useCase = proxy(VirtualDisplayUseCase::class.java) { _, method, _ ->
                defaultValue(method.returnType)
            },
            recorder = recorder,
        )

        val saved = tool.call(
            JsonObject().apply {
                addProperty("action", "record_save")
                addProperty("name", "demo")
                addProperty("script", "tap 1 2\ninvalid_step\nswipe 1 2 3 4")
            },
        ) as ToolResult.Value
        assertEquals(2, savedSteps?.size)
        assertEquals(1, saved.structured!!.asJsonObject.get("invalid_script_lines").asInt)
        assertEquals(
            2,
            saved.structured.asJsonObject.getAsJsonArray("invalid_script_line_numbers")[0].asInt,
        )

        // "NaN".toFloat() parses to Float.NaN: must be refused before playback starts.
        val nanPlay = tool.call(
            JsonObject().apply {
                addProperty("action", "record_play")
                addProperty("recording_id", "id-1")
                addProperty("speed", "NaN")
            },
        )
        assertTrue(nanPlay is ToolResult.Error)
    }

    private fun newTool(
        useCase: VirtualDisplayUseCase,
        recorder: VirtualDisplayRecorder = proxy(VirtualDisplayRecorder::class.java) { _, method, _ ->
            defaultValue(method.returnType)
        },
    ): VirtualDisplayTool = VirtualDisplayTool(
        context = ContextWrapper(null),
        virtualDisplayUseCase = useCase,
        recorder = recorder,
        playRecordingUseCase = proxy(PlayVirtualDisplayRecordingUseCase::class.java) { _, method, _ ->
            defaultValue(method.returnType)
        },
        logRecorder = proxy(VirtualDisplayLogRecorder::class.java) { _, method, _ ->
            defaultValue(method.returnType)
        },
    )

    private fun defaultValue(returnType: Class<*>): Any? = when {
        returnType == java.lang.Boolean.TYPE -> false
        returnType == java.lang.Integer.TYPE -> 0
        returnType == java.lang.Long.TYPE -> 0L
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> proxy(iface: Class<T>, handler: InvocationHandler): T =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), handler) as T
}
