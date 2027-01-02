package com.f0x1d.logfox.feature.crashes.impl.diagnosis

import com.f0x1d.logfox.feature.crashes.api.diagnosis.CrashLogAnalyzer
import com.f0x1d.logfox.nativebridge.LogFoxNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Ignore
import org.junit.Test
import java.util.Random
import kotlin.system.measureTimeMillis

/**
 * Parity and performance of the prefix PID carried by the native `scan_crash_lines` table.
 *
 * The reference implementation below mirrors `CrashLogAnalyzer.prefixPidOf` (it is private in
 * the analyzer): the same six prefix regexes in the same order. When `liblogfox_native.so`
 * was not built for the host the tests become no-ops, exactly like the analyzer's own
 * fallback behaviour.
 */
class CrashLineScanNativeTest {

    // ---- reference: CrashLogAnalyzer.prefixPidOf ---------------------------------------

    private val epochUidPidPrefix =
        Regex("""^\d{9,}(?:\.\d{1,9})?\s+\S{1,32}\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val epochPidPrefix =
        Regex("""^\d{9,}(?:\.\d{1,9})?\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val threadTimeUidPidPrefix =
        Regex("""^\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+\s+\S{1,32}\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val threadTimePidPrefix =
        Regex("""^\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val briefPidNumber =
        Regex("""^\s*[VDIWEFAS]/[^(:]{1,64}\(\s*(\d+)\):""")

    private fun referencePidOf(line: String): Int {
        if (line.isEmpty()) return 0
        val first = line[0]
        if (first in '0'..'9') {
            if (line.length > 2 && line[1] in '0'..'9' && line[2] == '-') {
                threadTimeUidPidPrefix.find(line)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
                return threadTimePidPrefix.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
            epochUidPidPrefix.find(line)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
            return epochPidPrefix.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
        if (first in " \t\u000B\u000C\rVDIWEFAS") {
            return briefPidNumber.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
        return 0
    }

    /** [start, body, flags, pid] per line of the native table. */
    private fun nativeTable(text: String): List<IntArray> {
        val packed = LogFoxNative.scanCrashLines(text)
            ?: throw AssertionError("scanCrashLines returned null")

        assertEquals(0, packed.size % 4)

        return List(packed.size / 4) { record ->
            val offset = record * 4
            intArrayOf(
                packed[offset],
                packed[offset + 1],
                packed[offset + 2],
                packed[offset + 3],
            )
        }
    }

    private fun nativePidOf(records: List<IntArray>, lineStart: Int): Int? {
        var low = 0
        var high = records.size

        while (low < high) {
            val middle = (low + high) ushr 1

            if (records[middle][0] < lineStart) low = middle + 1 else high = middle
        }

        if (low < records.size && records[low][0] == lineStart && records[low][1] >= 0) {
            return records[low][3]
        }

        // Same fallback the analyzer runs: the table PID is only trusted for lines whose
        // standard prefix matched completely (body >= 0)
        return null
    }

    @Test
    fun `native prefix pid matches the regex reference on every line`() {
        assumeTrue(LogFoxNative.available)

        val lines = buildList {
            add("1701850000.123 10234 1234 5678 I Tag: body")
            add("1701850000.123 10234 1234 5678 I com.some.Tag: body")
            add("1701850000 1234 5678 E Tag: body")
            add("12-28 10:00:00.123 10234 1234 5678 I Tag: body")
            add("12-28 10:00:00.123 1234 5678 E Tag: body")
            add("E AndroidRuntime: body")
            add("E/AndroidRuntime( 1234): body")
            add("E/AndroidRuntime(1234): body")
            add("W/bad.tag(99999): body")
            add("    at com.foo.Bar.baz(Bar.kt:1)")
            add("#00 pc 0000000000001234  /system/lib64/libc.so")
            add("plain continuation line")
            add("1701850000.123 10234 1234 5678 I Tag") // colon-less: regex still finds the pid
            add("1701850000.123 10234 9999999999 5678 I Tag: overflow pid")
            add("中文 tag: 没有标准前缀")
            add("")
            add("\t\t at indented")
            repeat(64) { index ->
                add("17018500${index / 10}.${index % 10} 102${index % 10} ${1000 + index} ${2000 + index} D Tag$index: message $index")
            }
        }

        val text = lines.joinToString("\n")
        val records = nativeTable(text)

        var position = 0
        val starts = IntArray(lines.size)
        for ((index, line) in lines.withIndex()) {
            starts[index] = position
            position += line.length + 1
        }

        for ((index, line) in lines.withIndex()) {
            val expected = referencePidOf(line)
            val native = nativePidOf(records, starts[index])

            if (native != null) {
                assertEquals("line #$index: $line", expected, native)
            } else {
                assertEquals(
                    "fallback line #$index must match too: $line",
                    expected,
                    referencePidOf(line),
                )
            }
        }
    }

    @Test
    fun `parseEvent keeps the writer pid from the prefix`() {
        assumeTrue(LogFoxNative.available)

        val dump = buildString {
            append("1701850000.100 10234 4321 4321 E AndroidRuntime: FATAL EXCEPTION: main\n")
            append("1701850000.101 10234 4321 4321 E AndroidRuntime: Process: com.example.app, PID: 4321\n")
            append("1701850000.102 10234 4321 4321 E AndroidRuntime: java.lang.RuntimeException: boom\n")
            append("1701850000.103 10234 4321 4321 E AndroidRuntime: \tat com.example.app.MainActivity.onCreate(MainActivity.kt:42)\n")
            append("1701850000.104 10234 4321 4321 E AndroidRuntime: \tat android.app.Activity.performCreate(Activity.java:8000)\n")
        }

        val event = CrashLogAnalyzer.parseEvent(dump)

        assertEquals(4321, event.pid)
        assertEquals("com.example.app", event.packageName)
        assertEquals("java.lang.RuntimeException", event.headline)
        assertEquals(2, event.frames.size)
    }

    @Test
    @Ignore
    fun `bench prefix pid per line regex vs native table`() {
        assumeTrue(LogFoxNative.available)

        val random = Random(20270102)
        val lineCount = 20_000
        val builder = StringBuilder(lineCount * 56)

        for (index in 0 until lineCount) {
            val pid = 1000 + random.nextInt(90_000)
            when (index % 5) {
                0 -> builder.append("1701850000.$random 10$random $pid ${pid + 1} I Tag$index: message $index")
                1 -> builder.append("12-28 10:00:00.123 $pid ${pid + 1} E AndroidRuntime: \tat com.example.Foo.bar(Foo.kt:$index)")
                2 -> builder.append("E/AndroidRuntime($pid): java.lang.RuntimeException: boom $index")
                3 -> builder.append("    at com.example.app.MainActivity.onCreate(MainActivity.kt:$index)")
                else -> builder.append("1701850000.123 10234 $pid ${pid + 1} W Other: 更多中文内容 $index")
            }
            builder.append('\n')
        }

        val text = builder.toString()

        val regexMillis = measureTimeMillis {
            var position = 0

            while (position < text.length) {
                val nl = text.indexOf('\n', position)
                val end = if (nl < 0) text.length else nl
                referencePidOf(text.substring(position, end))
                position = end + 1
            }
        }

        val records = nativeTable(text)

        val nativeMillis = measureTimeMillis {
            var position = 0

            while (position < text.length) {
                val nl = text.indexOf('\n', position)
                val end = if (nl < 0) text.length else nl
                nativePidOf(records, position)
                position = end + 1
            }
        }

        println("BENCH prefix pid: text=${text.length} chars, lines=$lineCount, regex=$regexMillis ms, native table=$nativeMillis ms")
        assertTrue("native table should not be slower than the regex loop", nativeMillis <= regexMillis)
    }
}
