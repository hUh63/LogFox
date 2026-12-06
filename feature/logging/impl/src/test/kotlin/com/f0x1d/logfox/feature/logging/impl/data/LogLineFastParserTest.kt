package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogLineFastParserTest {

    @Test
    fun `parses a standard epoch line`() {
        val parsed = LogLineFastParser.parse("1701850000.123456789 10234 1234 5678 I Tag: message")

        requireNotNull(parsed)

        assertEquals(1701850000123L, parsed.dateAndTime)
        assertEquals("10234", parsed.uid)
        assertEquals("1234", parsed.pid)
        assertEquals("5678", parsed.tid)
        assertEquals(LogLevel.INFO, parsed.level)
        assertEquals("Tag", parsed.tag)
        assertEquals("message", parsed.content)
    }

    @Test
    fun `parses a line without a fraction`() {
        val parsed = LogLineFastParser.parse("1701850000 10234 1234 5678 E Foo: crash")

        requireNotNull(parsed)

        assertEquals(1701850000000L, parsed.dateAndTime)
        assertEquals(LogLevel.ERROR, parsed.level)
        assertEquals("crash", parsed.content)
    }

    @Test
    fun `fraction is right padded to milliseconds`() {
        assertEquals(1701850000500L, LogLineFastParser.parse("1701850000.5 1 1 1 I T: x")?.dateAndTime)
        assertEquals(1701850000050L, LogLineFastParser.parse("1701850000.05 1 1 1 I T: x")?.dateAndTime)
        assertEquals(1701850000123L, LogLineFastParser.parse("1701850000.123456789 1 1 1 I T: x")?.dateAndTime)
    }

    @Test
    fun `tag keeps inner spaces`() {
        val parsed = LogLineFastParser.parse("1701850000.1 1 1 1 W My Tag: boom")

        requireNotNull(parsed)

        assertEquals("My Tag", parsed.tag)
        assertEquals("boom", parsed.content)
    }

    @Test
    fun `empty content is allowed`() {
        val parsed = LogLineFastParser.parse("1701850000 1 1 1 I T:")

        requireNotNull(parsed)

        assertEquals("", parsed.content)
    }

    @Test
    fun `named uid is parsed`() {
        val parsed = LogLineFastParser.parse("1701850000.1 u0_a123 1000 1000 D ActivityManager: x")

        requireNotNull(parsed)

        assertEquals("u0_a123", parsed.uid)
        assertEquals("1000", parsed.pid)
    }

    @Test
    fun `assert level maps to fatal`() {
        assertEquals(LogLevel.FATAL, LogLineFastParser.parse("1701850000 1 1 1 A T: x")?.level)
    }

    @Test
    fun `rejects non log lines`() {
        assertNull(LogLineFastParser.parse("--------- beginning of main"))
        assertNull(LogLineFastParser.parse("    at com.example.Thing.run(Thing.kt:12)"))
        assertNull(LogLineFastParser.parse(""))
    }

    @Test
    fun `rejects the legacy threadtime format so the regex fallback can handle it`() {
        assertNull(LogLineFastParser.parse("01-01 12:34:56.789  1234  5678 I Tag     : message"))
    }
}
