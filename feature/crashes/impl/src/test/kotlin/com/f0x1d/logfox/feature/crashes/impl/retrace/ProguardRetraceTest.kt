package com.f0x1d.logfox.feature.crashes.impl.retrace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the ProGuard/R8 retracer.
 *
 * These cases exist because every one of them was either broken or at risk of being broken
 * while the index was rewritten for large mappings: method names were once restored as the
 * obfuscated name, CRLF files produced no classes at all, and a blank line inside a class
 * detached its methods.
 */
class ProguardRetraceTest {

    private val mapping = """
        com.example.Outer -> a:
            java.lang.String name -> a
            10:20:void doWork(int) -> b
            30:30:void doWork(java.lang.String) -> c
            12:34:void inlined(int):56:58 -> d
        com.example.Inner${'$'}Impl -> b.c:
            5:5:void run() -> a
    """.trimIndent()

    private val retrace = ProguardRetrace.parse(mapping)

    @Test
    fun `frame uses the source range`() {
        assertEquals(
            "    at com.example.Outer.doWork(Outer.java:15)",
            retrace.retraceLine("    at a.b(a.java:15)"),
        )
    }

    @Test
    fun `overload is picked by line number`() {
        assertEquals(
            "    at com.example.Outer.doWork(Outer.java:30)",
            retrace.retraceLine("    at a.c(a.java:30)"),
        )
    }

    @Test
    fun `inline frame maps the obfuscated range back`() {
        assertEquals(
            "    at com.example.Outer.inlined(Outer.java:13)",
            retrace.retraceLine("    at a.d(a.java:57)"),
        )
    }

    @Test
    fun `nested classes keep their simple name`() {
        assertEquals(
            "    at com.example.Inner${'$'}Impl.run(Inner.java:5)",
            retrace.retraceLine("    at b.c.a(b.c.a:5)"),
        )
    }

    @Test
    fun `class headers are replaced`() {
        assertEquals("com.example.Outer: boom", retrace.retraceLine("a: boom"))
        assertEquals(
            "Caused by: com.example.Inner${'$'}Impl: bad",
            retrace.retraceLine("Caused by: b.c: bad"),
        )
    }

    @Test
    fun `unknown frames are left untouched`() {
        assertEquals("    at z.z(z.java:1)", retrace.retraceLine("    at z.z(z.java:1)"))
        assertEquals("    at a.b(a.java:999)", retrace.retraceLine("    at a.b(a.java:999)"))
    }

    @Test
    fun `multi-line text keeps its layout`() {
        assertEquals(
            "java.lang.RuntimeException: x\n    at com.example.Outer.doWork(Outer.java:15)\n",
            retrace.retrace("java.lang.RuntimeException: x\n    at a.b(a.java:15)\n"),
        )
    }

    @Test
    fun `CRLF mapping is parsed`() {
        val crlf = ProguardRetrace.parse(mapping.replace("\n", "\r\n"))

        assertEquals(
            "    at com.example.Outer.doWork(Outer.java:15)",
            crlf.retraceLine("    at a.b(a.java:15)"),
        )
    }

    @Test
    fun `blank line does not detach the current class`() {
        val blank = ProguardRetrace.parse("com.x.A -> a:\n\n    1:1:void f() -> b\n")

        assertEquals("    at com.x.A.f(A.java:1)", blank.retraceLine("    at a.b(a.java:1)"))
    }

    @Test(expected = NotAMappingException::class)
    fun `non mapping text is rejected`() {
        ProguardRetrace.parse("just some text\nand another line")
    }

    @Test
    fun `method limit is reported`() {
        val limit = ProguardRetrace.adaptiveMaxMethods()
        assertTrue("limit must be positive", limit > 0)
        assertTrue("limit must not exceed the hard ceiling", limit <= ProguardRetrace.MAX_METHODS)
    }
}
