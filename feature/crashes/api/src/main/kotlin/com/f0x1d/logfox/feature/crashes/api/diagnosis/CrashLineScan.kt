package com.f0x1d.logfox.feature.crashes.api.diagnosis

import com.f0x1d.logfox.nativebridge.LogFoxNative

/**
 * Per-line annotations of a crash dump, computed by ONE native pass (`scan_crash_lines`).
 *
 * `CrashLogAnalyzer.parseEvent` walks the dump four times (package/PID probe, frame and
 * exception loop, ANR reason, native signal). Each of those loops called `bodyOf` per line, and
 * `bodyOf` made a JNI call (`stripPrefixBodyStart`) plus one UTF-16 copy of the line, with regex
 * fallbacks when the library was missing - on a 1 MB dump that is tens of thousands of JNI
 * crossings per pass. The native scan answers the per-line questions once:
 *
 * - where the body starts after the standard logcat prefix (relative to the line, -1 = no
 *   standard prefix, the Kotlin fallbacks stay in charge),
 * - cheap flags: blank body, Java-frame / native-frame / exception-class candidates,
 * - the PID parsed out of the line's standard prefix (0 when absent), so the writer-PID
 *   continuity check no longer runs one or two regex finds per line.
 *
 * The flags are a superset of the Kotlin regexes, so a flag being clear is a proof the regex
 * cannot match, and a flag being set still runs the regex: the result is identical to the
 * per-line path.
 */
internal class CrashLineScan private constructor(private val packed: IntArray) {

    private val count: Int = packed.size / RECORD

    /** Index of the record whose line starts at [lineStart], or -1. */
    fun indexOf(lineStart: Int): Int {
        var low = 0
        var high = count

        while (low < high) {
            val middle = (low + high) ushr 1

            if (packed[middle * RECORD] < lineStart) low = middle + 1 else high = middle
        }

        return if (low < count && packed[low * RECORD] == lineStart) low else -1
    }

    /** Body start inside the line (relative), or -1 when the line has no standard prefix. */
    fun bodyStart(record: Int): Int = packed[record * RECORD + 1]

    fun flags(record: Int): Int = packed[record * RECORD + 2]

    /**
     * PID parsed out of the line's standard prefix (`E/Tag( 1234):` included), 0 when the
     * line carries none - the same value the regex fallback in
     * [CrashLogAnalyzer.prefixPidOf] would produce, without the per-line regex finds.
     */
    fun pid(record: Int): Int = packed[record * RECORD + 3]

    companion object {
        const val FLAG_BLANK = 1
        const val FLAG_JAVA_FRAME = 2
        const val FLAG_NATIVE_FRAME = 4
        const val FLAG_EXCEPTION_CANDIDATE = 8

        /** 4 ints per line: line start, body start, flags, prefix PID. */
        private const val RECORD = 4

        fun of(text: String): CrashLineScan? {
            val packed = LogFoxNative.scanCrashLines(text) ?: return null

            if (packed.size < RECORD || packed.size % RECORD != 0) return null

            return CrashLineScan(packed)
        }
    }
}
