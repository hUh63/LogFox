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

    fun matches(line: LogLine): Boolean {
        if (line.level == LogLevel.ERROR || line.level == LogLevel.FATAL) return true
        if (line.tag.startsWith("DEBUG") || line.tag in notableTags) return true
        return notableContents.any { token -> line.content.contains(token) }
    }
}
