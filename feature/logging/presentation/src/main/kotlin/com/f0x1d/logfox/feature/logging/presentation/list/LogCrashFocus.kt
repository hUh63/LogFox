package com.f0x1d.logfox.feature.logging.presentation.list

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * "Only crashes" noise filter, ported from the crash log grabber app: keeps error/fatal rows
 * plus the lines Android uses to report a Java crash, a native tombstone and an ANR.
 *
 * Deliberately a pure function of one line so the incremental list mapper and the copy/export
 * matcher evaluate exactly the same set.
 */
internal object LogCrashFocus {

    private val notableTags = setOf(
        "AndroidRuntime",
        "ActivityManager",
        "ActivityTaskManager",
        "WindowManager",
        "InputDispatcher",
        "libc",
        "System.err",
    )

    private val notableContents = listOf(
        "FATAL EXCEPTION",
        "Fatal signal",
        "ANR in ",
        "has died",
        "Force finishing",
        "Force stopping",
        "beginning of crash",
        "*** *** ***",
        "Abort message",
        "Backtrace:",
        "Caused by:",
        "Sending signal",
    )

    /**
     * Every token is ASCII, so a character outside that range can never start one.
     */
    private const val ASCII_CHARS = 128

    /**
     * The characters a notable token can start with.
     *
     * Twelve `contains()` calls scanned a line twelve times for every line that matched none of
     * them - which is almost every line - so the scan is now one pass over the characters with a
     * table lookup, and only a position whose character *can* start a token is actually compared.
     * The result is exactly the same as the plain `contains` chain.
     */
    private val notableStartChars = BooleanArray(ASCII_CHARS).apply {
        for (token in notableContents) {
            val code = token[0].code

            if (code < ASCII_CHARS) this[code] = true
        }
    }

    fun matches(line: LogLine): Boolean {
        if (line.level == LogLevel.ERROR || line.level == LogLevel.FATAL) return true
        if (line.tag.startsWith("DEBUG") || line.tag in notableTags) return true
        return containsNotable(line.content)
    }

    /** True when [content] contains one of [notableContents] (the same as `any { contains(it) }`). */
    private fun containsNotable(content: String): Boolean {
        for (index in content.indices) {
            val char = content[index]
            val code = char.code

            if (code >= ASCII_CHARS || !notableStartChars[code]) continue

            for (token in notableContents) {
                if (token[0] == char && content.startsWith(token, index)) return true
            }
        }

        return false
    }
}
