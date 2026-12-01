package com.f0x1d.logfox.feature.logging.impl.dmesg

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DmesgParserTest {

    @Test
    fun `parses a plain line`() {
        val lines = DmesgParser.parse("[    0.000000] Booting Linux on physical CPU 0x0")

        assertEquals(1, lines.size)
        assertEquals(LogLevel.INFO, lines[0].level)
        assertEquals("[    0.000000] Booting Linux on physical CPU 0x0", lines[0].originalContent)
    }

    @Test
    fun `maps kernel levels`() {
        val text = """
            [    1.000000] <0>panic
            [    1.100000] <3>error
            [    1.200000] <4>warn
            [    1.300000] <6>info
            [    1.400000] <7>debug
        """.trimIndent()

        val lines = DmesgParser.parse(text)

        assertEquals(5, lines.size)
        assertEquals(LogLevel.FATAL, lines[0].level)
        assertEquals(LogLevel.ERROR, lines[1].level)
        assertEquals(LogLevel.WARNING, lines[2].level)
        assertEquals(LogLevel.INFO, lines[3].level)
        assertEquals(LogLevel.DEBUG, lines[4].level)
    }

    @Test
    fun `keeps level marker inside the content`() {
        val lines = DmesgParser.parse("[   12.345678] <6>init: Starting service")

        assertEquals(1, lines.size)
        assertEquals("[   12.345678] <6>init: Starting service", lines[0].content)
    }

    @Test
    fun `appends continuation lines to the previous record`() {
        val text = """
            [    5.000000] <3>Call trace:
            ffffff8000000000 kernel_panic+0x10
            ffffff8000000001 second_frame+0x20
            [    6.000000] <6>next record
        """.trimIndent()

        val lines = DmesgParser.parse(text)

        assertEquals(2, lines.size)
        assertTrue(lines[0].originalContent.contains("Call trace:"))
        assertTrue(lines[0].originalContent.contains("kernel_panic+0x10"))
        assertTrue(lines[0].originalContent.contains("second_frame+0x20"))
        assertEquals("[    6.000000] <6>next record", lines[1].originalContent)
    }

    @Test
    fun `ignores leading garbage before the first record`() {
        val text = """
            dmesg: something on stderr
            [    1.000000] real record
        """.trimIndent()

        val lines = DmesgParser.parse(text)

        assertEquals(1, lines.size)
        assertEquals("[    1.000000] real record", lines[0].originalContent)
    }

    @Test
    fun `ids are sequential from startingId`() {
        val text = "[   1.000000] a\n[   2.000000] b\n[   3.000000] c"

        val lines = DmesgParser.parse(text, startingId = 100L)

        assertEquals(listOf(100L, 101L, 102L), lines.map { it.id })
    }

    @Test
    fun `empty output yields nothing`() {
        assertEquals(0, DmesgParser.parse("").size)
    }

    @Test
    fun `line without timestamp after a record is appended not dropped`() {
        val lines = DmesgParser.parse("[  1.000000] <4>warning\ncontinued detail")

        assertEquals(1, lines.size)
        assertEquals("[  1.000000] <4>warning\ncontinued detail", lines[0].originalContent)
    }
}
