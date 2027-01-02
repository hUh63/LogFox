package com.f0x1d.logfox.filters

import com.f0x1d.logfox.feature.filters.api.model.UserFilter
import com.f0x1d.logfox.feature.filters.api.model.compileMatcher
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.nativebridge.LogFoxNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Random

/**
 * Independent-oracle checks of the compiled user-filter matcher (regex via the native engine,
 * literal via String.contains, scalar predicates) and the 50k-row cost of the active path.
 */
class FilterMatcherNativeParityTest {

    private fun line(id: Long, tag: String, content: String, pkg: String = "com.demo.app", level: LogLevel = LogLevel.ERROR) =
        LogLine(
            id = id,
            dateAndTime = id,
            uid = "1000",
            pid = "100",
            tid = "101",
            packageName = pkg,
            level = level,
            tag = tag,
            content = content,
            originalContent = content,
        )

    /** Independent reference implementation using plain Kotlin String/Regex predicates. */
    private fun referenceMatches(f: UserFilter, line: LogLine): Boolean {
        val tagPattern = f.tag
        val contentPattern = f.content
        val tagOk = tagPattern == null || if (f.tagRegex) Regex(tagPattern).containsMatchIn(line.tag) else line.tag.contains(tagPattern)
        val contentOk = contentPattern == null ||
            (if (f.contentRegex) Regex(contentPattern).containsMatchIn(line.content) else line.content.contains(contentPattern))
        val base = (f.allowedLevels.isEmpty() || line.level in f.allowedLevels) &&
            (f.packageName == null || f.packageName == line.packageName) &&
            tagOk && contentOk
        return if (f.including) base else base
    }

    @Test
    fun `compiled matcher matches independent Kotlin oracle on 10k mixed lines`() {
        assumeTrue(LogFoxNative.available)

        val random = Random(123)
        val tags = listOf("MyApp", "Net", "Net42", "System", "DEBUG")
        val words = listOf("Error", "ErrorCode", "timeout", "noise", "retry", "ok")

        val rows = ArrayList<LogLine>(10_000)
        for (i in 0 until 10_000) {
            val tag = tags[random.nextInt(tags.size)]
            val content = (0 until (1 + random.nextInt(5))).joinToString(" ") { words[random.nextInt(words.size)] } +
                if (i % 97 == 0) "\nstack frame at MyApp" else ""
            rows.add(
                line(
                    i.toLong(), tag, content,
                    if (i % 4 == 0) "com.other" else "com.demo.app",
                    if (i % 3 == 0) LogLevel.WARNING else LogLevel.ERROR,
                ),
            )
        }

        val filterSets = listOf(
            listOf(UserFilter(tag = "MyApp"), UserFilter(including = false, content = "noise")),
            listOf(UserFilter(tag = "^Net\\d*$", tagRegex = true), UserFilter(content = "Err(or|Code)", contentRegex = true)),
            listOf(
                UserFilter(content = "timeout", contentRegex = false, packageName = "com.demo.app", allowedLevels = listOf(LogLevel.ERROR)),
                UserFilter(including = false, content = "retry|noise", contentRegex = true),
            ),
        )

        for ((setIdx, filters) in filterSets.withIndex()) {
            val matcher = filters.compileMatcher()
            val compiled = filters
            val expected = rows.filter { row ->
                val excluding = compiled.filter { !it.including }.any { referenceMatches(it, row) }
                if (excluding) false else {
                    val including = compiled.filter { it.including }
                    including.isEmpty() || including.any { referenceMatches(it, row) }
                }
            }

            // Active per-row path (what consumers fall back to when batchMatches is null)
            assertNull(matcher.batchMatches(rows))
            assertEquals("set #$setIdx", expected, rows.filter { matcher.matches(it) })
        }
    }

    @Test
    fun `bench active per-line native regex filter over 50k rows`() {
        assumeTrue(LogFoxNative.available)

        val random = Random(7)
        val tags = listOf("Net", "MyApp", "ActivityManager", "Audio")
        val vocab = listOf("connect", "timeout", "retry", "ok", "Error", "ErrorCode", "state", "packet")

        val rows = ArrayList<LogLine>(50_000)
        for (i in 0 until 50_000) {
            rows.add(line(i.toLong(), tags[i % tags.size], (0 until 18).joinToString(" ") { vocab[random.nextInt(vocab.size)] }))
        }

        val matcher = listOf(
            UserFilter(content = "Err(or|Code)", contentRegex = true),
            UserFilter(tag = "^Net\\d*$", tagRegex = true),
            UserFilter(including = false, content = "timeout.*packet", contentRegex = true),
        ).compileMatcher()

        val matched = rows.filter { matcher.matches(it) }
        repeat(4) { rows.filter { matcher.matches(it) } }

        val times = LongArray(5)
        for (round in 0 until 5) {
            val t = System.nanoTime()
            rows.filter { matcher.matches(it) }
            times[round] = System.nanoTime() - t
        }
        times.sort()
        val medianMs = times[2] / 1_000_000.0

        println(String.format(java.util.Locale.ROOT, "BENCH filter_per_row_native_regex rows=50000 median_ms=%.2f matched=%d", medianMs, matched.size))
        assertTrue(matched.isNotEmpty())
    }
}
