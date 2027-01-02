package com.f0x1d.logfox.feature.crashes.impl.diagnosis

import com.f0x1d.logfox.nativebridge.LogFoxNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Ignore
import org.junit.Test
import java.util.Random
import kotlin.system.measureTimeMillis

/**
 * Parity and performance of the native search-highlight ranges
 * (`LogFoxNative.scanContainsRanges`) against the Kotlin loop they replace:
 * `text.indexOf(query, index, ignoreCase = true)` + `index += query.length`.
 *
 * When `liblogfox_native.so` was not built for the host the tests become no-ops, exactly like
 * the search in `CrashDetailsEffectHandler` silently keeps its Kotlin fallback.
 */
class SearchRangesNativeTest {

    /** The reference loop, verbatim from the search handler it replaces. */
    private fun referenceRanges(text: String, query: String, maxMatches: Int): List<IntRange> {
        if (query.isEmpty() || text.isEmpty()) return emptyList()

        val ranges = ArrayList<IntRange>()
        var index = 0

        while (ranges.size < maxMatches) {
            index = text.indexOf(query, index, ignoreCase = true)

            if (index == -1) break

            ranges += index until index + query.length
            index += query.length
        }

        return ranges
    }

    private fun nativeRanges(text: String, query: String, maxMatches: Int): List<IntRange>? {
        val packed = LogFoxNative.scanContainsRanges(text, query, ignoreCase = true, maxMatches = maxMatches)
            ?: return null

        val ranges = ArrayList<IntRange>(packed.size / 2)

        for (index in packed.indices step 2) {
            val start = packed[index]
            val length = packed[index + 1]

            ranges += start until start + length
        }

        return ranges
    }

    @Test
    fun `native search ranges match the kotlin indexOf loop`() {
        assumeTrue(LogFoxNative.available)

        val texts = listOf(
            "FATAL EXCEPTION: main\nProcess: com.example.app, PID: 1234\n" +
                "java.lang.RuntimeException: boom\n\tat com.example.MainActivity.onCreate(MainActivity.kt:42)\n" +
                "\tat android.app.Activity.performCreate(Activity.java:8000)\n" +
                "Caused by: java.lang.IllegalStateException: state",
            "aaaa",
            "",
            "needle longer than the text",
            "勢difficult situation: 中文日志内容包含 KELVIN \u212A sign",
            "Turkish dotted İ uppercase dotless ı and emoji 😀 here",
            "\uD835\uDC00math surrogate pair \uD835\uDC00 end",
            "ababababab",
        )
        val queries = listOf(
            "a", "at", "FATAL", "fatal", "Exception", "exception",
            "MainActivity", "中文", "\u212A", "k", "İ", "ı", "😀",
            "state", "boom", "zzz", "", "\uD835\uDC00",
        )

        for (text in texts) {
            for (query in queries) {
                val expected = referenceRanges(text, query, 1_000)

                if (query.isEmpty()) {
                    // The caller guards the empty query before the native call; the wrapper
                    // answers null by contract (fall back)
                    assertEquals("text=${text.take(40)} query=$query", emptyList<IntRange>(), expected)
                    continue
                }

                val native = nativeRanges(text, query, 1_000)

                assertEquals("text=${text.take(40)} query=$query", expected, native)
            }
        }
    }

    @Test
    fun `native search ranges honour the match cap`() {
        assumeTrue(LogFoxNative.available)

        val text = "ab".repeat(5_000)
        val native = nativeRanges(text, "ab", 100)!!

        assertEquals(100, native.size)
        assertEquals(referenceRanges(text, "ab", 100), native)
    }

    @Test
    @Ignore
    fun `bench search highlight kotlin loop vs native ranges`() {
        assumeTrue(LogFoxNative.available)

        val random = Random(20270102)
        val words = arrayOf(
            "FATAL", "exception", "Process:", "com.example.app", "PID:", "1234",
            "java.lang.RuntimeException", "boom", "at", "MainActivity", "onCreate",
            "中文日志内容", "\uD835\uDC00", "Caused", "IllegalStateException",
        )
        val builder = StringBuilder(2_000_000)

        while (builder.length < 2_000_000) {
            builder.append(words[random.nextInt(words.size)])
            builder.append(' ')
            if (random.nextInt(12) == 0) builder.append('\n')
        }

        val text = builder.toString()

        // Two queries: a frequent one (the 1000-match cap stops both scans early, the common
        // interactive case) and an absent one (both engines must walk the whole text, the
        // worst case for a "no results" search)
        for (query in listOf("exception", "NoSuchNeedleAnywhere")) {
            val kotlinMillis = measureTimeMillis {
                referenceRanges(text, query, 1_000)
            }

            val nativeMillis = measureTimeMillis {
                nativeRanges(text, query, 1_000)
            }

            println("BENCH find-in-log: text=${text.length} chars, query=$query, kotlin loop=$kotlinMillis ms, native ranges=$nativeMillis ms")
            assertTrue("native ranges should not be slower than the kotlin loop", nativeMillis <= kotlinMillis)
        }
    }
}
