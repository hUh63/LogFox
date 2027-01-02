package com.f0x1d.logfox.feature.crashes.impl.retrace

import com.f0x1d.logfox.nativebridge.LogFoxNative
import org.junit.Ignore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureTimeMillis

/**
 * Parity between the Rust mapping index and the pure-Kotlin reference implementation.
 *
 * The native path is only used when `liblogfox_native.so` was built for the host; otherwise
 * [ProguardRetrace.parseFile] transparently uses the Kotlin parser and these tests become no-ops.
 */
class ProguardNativeTest {

    @Test
    fun `native parser and retracer match the Kotlin implementation`() {
        assumeTrue(LogFoxNative.available)

        val mapping = buildMapping(classes = 40, methodsPerClass = 12)
        val file = File.createTempFile("logfox-proguard-parity", ".txt")
        val kotlin = ProguardRetrace.parse(mapping)

        try {
            file.writeText(mapping)
            val native = ProguardRetrace.parseFile(file)
            assertTrue("native index should be active", native.isNative)

            try {
                val cases = mutableListOf<String>()
                for (c in 0 until 40) {
                    for (m in 0 until 12) {
                        val obfClass = "a" + (c % 10) + ".b" + (c / 10)
                        val obfMethod = "m" + (m % 5)
                        cases += "    at $obfClass.$obfMethod(X.java:${10 + m})"
                        cases += "    at $obfClass.$obfMethod(Unknown.java)"
                        cases += "    at $obfClass.$obfMethod(X.java:${50 + m})"
                    }
                    cases += "a${c % 10}.b${c / 10}: boom"
                    cases += "Caused by: a${c % 10}.b${c / 10}: bad"
                    cases += "Suppressed: a${c % 10}.b${c / 10}: suppressed"
                }
                cases += "token: 中文😀\n    at a0.b0.m0(X.java:10)\n"
                cases += "    at z.z(z.java:1)"
                cases += "    at a0.b0.m0(X.java:999999999999999999)"

                for (line in cases) {
                    assertEquals("line=$line", kotlin.retrace(line), native.retraceLine(line))
                }

                val stackTrace = cases.joinToString("\n")
                assertEquals(kotlin.retrace(stackTrace), native.retrace(stackTrace))
            } finally {
                native.close()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `crlf and non mapping files behave identically`() {
        assumeTrue(LogFoxNative.available)

        val mapping = "com.example.A -> a:\r\n\r\n    1:1:void f() -> b\r\n    2:2:void g():10:12 -> c\r\n"
        val file = File.createTempFile("logfox-proguard-crlf", ".txt")

        try {
            file.writeText(mapping)
            val kotlin = ProguardRetrace.parse(mapping)
            val native = ProguardRetrace.parseFile(file)
            assertTrue(native.isNative)

            try {
                for (line in listOf(
                    "    at a.b(a.java:1)",
                    "    at a.c(a.java:11)",
                    "a: error",
                    "    at a.b(a.java)",
                )) {
                    assertEquals(kotlin.retraceLine(line), native.retraceLine(line))
                }
            } finally {
                native.close()
            }

            file.writeText("not a mapping\nat all\n")
            try {
                ProguardRetrace.parseFile(file)
                org.junit.Assert.fail("expected NotAMappingException")
            } catch (_: NotAMappingException) {
                // expected
            }
        } finally {
            file.delete()
        }
    }

    @Test
    @Ignore
    fun `bench parse and retrace 200k methods`() {
        assumeTrue(LogFoxNative.available)

        val mapping = buildMapping(classes = 10_000, methodsPerClass = 20)
        val file = File.createTempFile("logfox-proguard-bench", ".txt")
        val stackTrace = (0 until 200).joinToString("\n") { "    at a${it % 10}.b${it / 10}.m${it % 5}(X.java:${10 + it % 20})" }

        try {
            file.writeText(mapping)

            val kotlinParseMs = measureTimeMillis {
                ProguardRetrace.parse(file.bufferedReader()).use { }
            }

            var native: ProguardRetrace
            val nativeParseMs = measureTimeMillis {
                native = ProguardRetrace.parseFile(file)
            }

            val kotlinRetraceMs = measureTimeMillis {
                ProguardRetrace.parse(file.bufferedReader()).use { it.retrace(stackTrace) }
            }
            val nativeRetraceMs = measureTimeMillis {
                repeat(10) { native.retrace(stackTrace) }
            } / 10

            println(
                "BENCH proguard methods=200000 file=${file.length()}B " +
                    "parseKotlin=${kotlinParseMs}ms parseNative=${nativeParseMs}ms " +
                    "retraceKotlin=${kotlinRetraceMs}ms retraceNative=${nativeRetraceMs}ms"
            )

            native.close()
        } finally {
            file.delete()
        }
    }

    private fun buildMapping(classes: Int, methodsPerClass: Int): String = buildString {
        for (c in 0 until classes) {
            append("com.example.Pkg${c / 100}.Class$c -> a${c % 10}.b${c / 10}:\n")
            for (m in 0 until methodsPerClass) {
                val start = 10 + m
                val end = start + 5
                val obf = "m${m % 5}"
                append("    $start:$end:void method$m(int) -> $obf\n")
                if (m % 3 == 0) {
                    append("    $start:$end:void inlined$m(int):${40 + m}:${45 + m} -> i$m\n")
                }
            }
        }
    }
}
