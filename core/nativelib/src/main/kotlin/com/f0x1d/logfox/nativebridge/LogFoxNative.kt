package com.f0x1d.logfox.nativebridge

/**
 * The JNI bridge to `liblogfox_native.so` (crate `native/logfox-native`).
 *
 * Two hot paths live in Rust:
 *
 * * the linear-time (Thompson NFA + Pike VM) regular expression engine that [com.f0x1d.logfox.mcp]
 *   uses for patterns a backtracking engine cannot run in bounded time, able to scan a whole
 *   buffer of lines in one call;
 * * the strict fast path of the logcat line parser, able to parse a whole buffer in one call.
 *
 * ## Everything here is optional
 *
 * The library is built by the release workflow into `app/src/main/jniLibs/<abi>/`; a build that
 * has no `.so` for the device ABI (a local debug build, an unsupported ABI, a failed build step)
 * simply gets [available] == false and every high level function answering "not available", so
 * the Kotlin implementations stay in charge. Nothing here ever throws into a caller because the
 * native side is missing or refused a pattern: a pattern the Rust engine cannot compile
 * (`available == true` but `compile` answers 0) is the same "fall back" case.
 *
 * The `external` declarations are what R8 must not rename - see the `-keep` rule for this class
 * in `app/proguard-rules.pro` (a renamed class or method changes the JNI symbol name and the
 * lookup fails at the first call).
 */
object LogFoxNative {

    /**
     * True when the shared library loaded. `System.loadLibrary` throws `UnsatisfiedLinkError`
     * for a missing library and `SecurityException` when the app is not allowed to load it, so
     * both are caught here: a device without the native library must keep working, only slower.
     */
    val available: Boolean = try {
        System.loadLibrary("logfox_native")

        true
    } catch (error: Throwable) {
        // Missing ABI, denied load, or a broken native initializer: every failure means the
        // Kotlin fallbacks stay in charge. Catching only UnsatisfiedLinkError/SecurityException
        // let an ExceptionInInitializerError escape into LogSecretFocus and crash the list.
        false
    }

    /** Result of one containment test: [UNAVAILABLE] means "use the Kotlin engine". */
    enum class MatchResult {
        MATCHED,
        NO_MATCH,
        /** The pattern is too expensive for the line: the caller reports it, never waits. */
        BUDGET_EXCEEDED,
        /** Native engine missing, handle invalid, or the call failed. */
        UNAVAILABLE,
    }

    /** One batch scan: the line indices that matched, and where the work budget ran out. */
    class ScanResult(
        /** NFA states of the compiled pattern (0 when the handle is unknown). */
        val stateCount: Int,
        /** Indices into the lines of the scanned text. */
        val matchedLines: IntArray,
        /** Line that exceeded the work budget, or -1 when the scan finished. */
        val budgetExceededLine: Int,
    ) {
        val budgetExceeded: Boolean get() = budgetExceededLine >= 0

        override fun toString(): String =
            "ScanResult(stateCount=$stateCount, matched=${matchedLines.size}, " +
                "budgetExceededLine=$budgetExceededLine)"
    }

    /** One parsed logcat line: slices of the line that was parsed, plus the derived fields. */
    class ParsedLine(
        val dateAndTime: Long,
        val uidStart: Int,
        val uidLength: Int,
        val pidStart: Int,
        val pidLength: Int,
        val tidStart: Int,
        val tidLength: Int,
        /** Index of `LogLevel` (`VERBOSE, DEBUG, INFO, WARNING, ERROR, FATAL, SILENT`). */
        val level: Int,
        val tagStart: Int,
        val tagLength: Int,
        val contentStart: Int,
        val contentLength: Int,
    ) {
        fun uid(line: String): String = line.substring(uidStart, uidStart + uidLength)

        fun pid(line: String): String = line.substring(pidStart, pidStart + pidLength)

        fun tid(line: String): String = line.substring(tidStart, tidStart + tidLength)

        fun tag(line: String): String = line.substring(tagStart, tagStart + tagLength)

        fun content(line: String): String =
            if (contentLength == 0) "" else line.substring(contentStart, contentStart + contentLength)
    }

    // ---- capture file analysis (pcap / pcapng / snoop) ---------------------------------------

    private external fun nativePcapOpen(
        maxFileBytes: Long,
        maxPackets: Int,
        maxStreams: Int,
        maxStreamBytes: Int,
        maxDnsRecords: Int,
        maxHttpTransactions: Int,
    ): Long

    private external fun nativePcapFeed(
        handle: Long,
        data: ByteArray,
        offset: Int,
        length: Int,
        eof: Boolean,
    ): Int

    private external fun nativePcapPackets(handle: Long): Int

    private external fun nativePcapError(handle: Long): String?

    private external fun nativePcapFinish(handle: Long, sourceName: String?, fileSize: Long): String

    private external fun nativePcapClose(handle: Long)

    /**
     * A streaming capture analysis session backed by the Rust parser (`pcap` module of the
     * native crate): pcap, pcapng and snoop containers, packet decoding, DNS/HTTP extraction and
     * TCP reassembly all run natively; the JVM only reads the input stream and decodes the JSON
     * result.
     */
    class PcapSession internal constructor(private val handle: Long) {

        /**
         * Feeds one chunk. Returns 0 to keep feeding, 1 when the parse failed (see [error]),
         * 2 when the parse ended early (packet/file limit reached), -1 on an unknown handle.
         */
        fun feed(data: ByteArray, offset: Int, length: Int, eof: Boolean): Int {
            if (handle == 0L) return -1

            return try {
                nativePcapFeed(handle, data, offset, length, eof)
            } catch (error: Throwable) {
                -1
            }
        }

        /** Packets seen so far, for the progress line. */
        fun packets(): Int {
            if (handle == 0L) return 0

            return try {
                nativePcapPackets(handle)
            } catch (error: Throwable) {
                0
            }
        }

        /** Why the parse failed, or null when it did not. */
        fun error(): String? {
            if (handle == 0L) return null

            return try {
                nativePcapError(handle)
            } catch (error: Throwable) {
                null
            }
        }

        /** Ends the parse and returns the JSON result (`{"ok":true,...}` / `{"ok":false,...}`). */
        fun finish(sourceName: String?, fileSize: Long?): String? {
            if (handle == 0L) return null

            return try {
                nativePcapFinish(handle, sourceName, fileSize ?: -1L)
            } catch (error: Throwable) {
                null
            }
        }

        /** Releases the native session. Safe to call twice or after a failure. */
        fun close() {
            if (handle == 0L) return

            try {
                nativePcapClose(handle)
            } catch (error: Throwable) {
                // Nothing to recover: the session is released either way
            }
        }
    }

    /**
     * Opens a capture analysis session, or null when the native library is missing or refused
     * the limits. The caller feeds the file and closes the session in a `finally`.
     */
    fun openPcapSession(
        maxFileBytes: Long,
        maxPackets: Int,
        maxStreams: Int,
        maxStreamBytes: Int,
        maxDnsRecords: Int,
        maxHttpTransactions: Int,
    ): PcapSession? {
        if (!available) return null

        val handle = try {
            nativePcapOpen(
                maxFileBytes,
                maxPackets,
                maxStreams,
                maxStreamBytes,
                maxDnsRecords,
                maxHttpTransactions,
            )
        } catch (error: Throwable) {
            0L
        }

        return if (handle == 0L) null else PcapSession(handle)
    }

    // ---- dex parsing (dex module of the native crate) -----------------------------------------

    private external fun nativeDexParse(
        bytes: ByteArray,
        dexName: String,
        limits: IntArray,
        verifyChecksum: Boolean,
    ): String?

    private external fun nativeDexParseClassMembers(
        bytes: ByteArray,
        classDataOff: Int,
        limits: IntArray,
    ): String?

    private external fun nativeDexScanStrings(
        bytes: ByteArray,
        needles: Array<String>,
        maxStrings: Int,
        limits: IntArray,
    ): String?

    private external fun nativeDexSearchStrings(
        bytes: ByteArray,
        query: String,
        regex: Boolean,
        ignoreCase: Boolean,
        maxResults: Int,
        maxLength: Int,
        maxStrings: Int,
        limits: IntArray,
    ): String?

    /**
     * Parses one dex entry in Rust: header, class definitions, method bodies and the API
     * reference index. Returns the JSON result, or null when the native library is missing or
     * the call failed.
     */
    fun dexParse(bytes: ByteArray, dexName: String, limits: IntArray, verifyChecksum: Boolean): String? {
        if (!available) return null

        return try {
            nativeDexParse(bytes, dexName, limits, verifyChecksum)
        } catch (error: Throwable) {
            null
        }
    }

    /** Reads the members of one class (`class_data_item`) in Rust. JSON result, or null. */
    fun dexParseClassMembers(bytes: ByteArray, classDataOff: Int, limits: IntArray): String? {
        if (!available) return null

        return try {
            nativeDexParseClassMembers(bytes, classDataOff, limits)
        } catch (error: Throwable) {
            null
        }
    }

    /** Scans the string table of one dex for fixed keyword needles. JSON result, or null. */
    fun dexScanStrings(bytes: ByteArray, needles: Array<String>, maxStrings: Int, limits: IntArray): String? {
        if (!available) return null

        return try {
            nativeDexScanStrings(bytes, needles, maxStrings, limits)
        } catch (error: Throwable) {
            null
        }
    }

    /**
     * Searches the string table of one dex by literal substring or regular expression. JSON
     * result (with `"fallback":true` when the Rust regex engine cannot handle the pattern), or
     * null when the native library is missing.
     */
    fun dexSearchStrings(
        bytes: ByteArray,
        query: String,
        regex: Boolean,
        ignoreCase: Boolean,
        maxResults: Int,
        maxLength: Int,
        maxStrings: Int,
        limits: IntArray,
    ): String? {
        if (!available) return null

        return try {
            nativeDexSearchStrings(bytes, query, regex, ignoreCase, maxResults, maxLength, maxStrings, limits)
        } catch (error: Throwable) {
            null
        }
    }

    // ---- APK keyword scan (apk_keywords module of the native crate) --------------------------

    private external fun nativeApkKeywordScan(
        bytes: ByteArray,
        length: Int,
        keywords: Array<String>,
    ): IntArray?

    /**
     * Single-pass ASCII case-folded multi-keyword scan over `bytes[0 until length]`. Returns the
     * matching indices into [keywords], or null when the native library is missing or the call
     * failed.
     */
    fun apkKeywordScan(bytes: ByteArray, length: Int, keywords: Array<String>): IntArray? {
        if (!available) return null

        return try {
            nativeApkKeywordScan(bytes, length, keywords)
        } catch (error: Throwable) {
            null
        }
    }

    // ---- ProGuard/R8 mapping index (proguard module of the native crate) --------------------

    private external fun nativeProguardParse(path: String, maxMethods: Int): Long

    private external fun nativeProguardRetrace(handle: Long, text: String): String?

    private external fun nativeProguardFree(handle: Long)

    /**
     * Parses a mapping file straight from disk into a native index and returns its handle, or a
     * negative status: -1 not a mapping, -2 too many methods, -3 unsupported content (fall back
     * to the Kotlin parser), -4 unreadable.
     */
    fun openProguardMapping(path: String, maxMethods: Int): Long {
        if (!available) return -3L

        return try {
            nativeProguardParse(path, maxMethods)
        } catch (error: Throwable) {
            -4L
        }
    }

    /** Retraces [text] with a native mapping handle; null means "use the Kotlin retracer". */
    fun retraceProguard(handle: Long, text: String): String? {
        if (!available || handle <= 0L) return null

        return try {
            nativeProguardRetrace(handle, text)
        } catch (error: Throwable) {
            null
        }
    }

    fun closeProguardMapping(handle: Long) {
        if (!available || handle <= 0L) return

        runCatching { nativeProguardFree(handle) }
    }

    // ---- raw JNI ---------------------------------------------------------------------------

    /** Compiles [pattern]; 0 means "this engine cannot handle that pattern". */
    private external fun nativeCompile(pattern: String, ignoreCase: Boolean): Long

    private external fun nativeFree(handle: Long)

    private external fun nativeStateCount(handle: Long): Int

    /** 1 = match, 0 = no match, -1 = unknown handle, -2 = work budget exceeded. */
    private external fun nativeMatches(handle: Long, text: String): Int

    /** `[status, stateCount, matchCount, problemLine, ...indices]`, or null for a bad handle. */
    private external fun nativeScan(handle: Long, text: String): IntArray?

    /** Flat records of [PARSE_STRIDE] longs per line, or null when the call failed. */
    private external fun nativeParseLines(text: String): LongArray?

    /** `[count, ...matchedLineIndices]` of the lines of `text` containing `needle`, or null. */
    private external fun nativeScanContains(text: String, needle: String, ignoreCase: Boolean): IntArray?

    /** Body start index after a standard logcat line prefix, or -1 when there is none. */
    private external fun nativeStripPrefixBodyStart(line: String): Int

    private external fun nativeScanCrashLines(text: String): IntArray?

    /** 1 = contains a secret, 0 = no, -1 = could not read the string (fall back). */
    private external fun nativeContainsSecret(text: String): Int

    /** `[count, ...matchedLineIndices]` of the lines of `text` with a secret, or null. */
    private external fun nativeScanSecrets(text: String): IntArray?

    /** `[count, start0, end0, ...]` leftmost-first match spans of `text`, or null. */
    private external fun nativeFindRanges(handle: Long, text: String, maxMatches: Int): IntArray?

    // ---- high level ------------------------------------------------------------------------

    /** Number of `long`s one parsed line occupies in the array [nativeParseLines] returns. */
    const val PARSE_STRIDE: Int = 12

    /**
     * Compiles [pattern] with the native engine. Returns the handle, or 0 when unavailable or
     * when the pattern needs a construct the linear engine cannot express - both mean "keep
     * using the Kotlin engine", so callers only have to test for 0.
     */
    fun compile(pattern: String, ignoreCase: Boolean): Long {
        if (!available) return 0L

        return try {
            nativeCompile(pattern, ignoreCase)
        } catch (error: Throwable) {
            0L
        }
    }

    /** Releases a handle from [compile]. Safe with 0, an unknown handle, or twice. */
    fun free(handle: Long) {
        if (!available || handle == 0L) return

        try {
            nativeFree(handle)
        } catch (error: Throwable) {
            // Nothing to recover: the handle is gone either way
        }
    }

    fun stateCount(handle: Long): Int {
        if (!available || handle == 0L) return 0

        return try {
            nativeStateCount(handle)
        } catch (error: Throwable) {
            0
        }
    }

    /**
     * Index in [line] where the body starts after a standard logcat prefix (threadtime / epoch,
     * with or without uid; brief / brief pid), or -1 when the line has no such prefix or the
     * library is missing. The regex fast path of `CrashLogAnalyzer.bodyOf` as one linear scan.
     */
    fun stripPrefixBodyStart(line: String): Int {
        if (!available || line.isEmpty()) return -1

        return try {
            nativeStripPrefixBodyStart(line)
        } catch (error: Throwable) {
            -1
        }
    }

    /**
     * Verdict of the «only secrets» line filter (JWT, labelled secret, 32..128 hex digest,
     * 40+ base64 blob) as one native pass instead of four regex engines per line.
     *
     * null means the native library is missing or failed: the Kotlin regexes take over.
     */
    fun containsSecret(text: String): Boolean? {
        if (!available || text.length < 16) return if (available) false else null

        return try {
            when (nativeContainsSecret(text)) {
                1 -> true
                0 -> false
                else -> null
            }
        } catch (error: Throwable) {
            null
        }
    }

    /**
     * Indices of the lines of [text] that carry a credential (JWT, labelled secret, 32..128 hex
     * digest, 40+ base64 blob), in one native call, with the same verdict as [containsSecret].
     *
     * The line split matches [scanLines]. Returns null when the engine is unavailable, the text
     * is too short or the call failed: the caller keeps its per-line loop and the answer is the
     * same.
     */
    fun scanSecretLines(text: String): IntArray? {
        if (!available || text.length < 16) return null

        val packed = try {
            nativeScanSecrets(text)
        } catch (error: Throwable) {
            null
        } ?: return null

        if (packed.isEmpty()) return null

        val count = packed[0].coerceAtLeast(0).coerceAtMost(packed.size - 1)

        return if (count == 0) IntArray(0) else packed.copyOfRange(1, 1 + count)
    }

    /** `containsMatchIn` for one text, with the budget reported instead of waited out. */
    /**
     * Single-pass crash dump annotation: `[lineStart, bodyStartRelative, flags]` per line of
     * [text] (see `crashlog::scan_crash_lines`). null when the library is missing or the text
     * could not be read: the caller keeps its per-line path.
     */
    fun scanCrashLines(text: String): IntArray? {
        if (!available || text.isEmpty()) return null

        return try {
            nativeScanCrashLines(text)?.takeIf { it.isNotEmpty() }
        } catch (error: Throwable) {
            null
        }
    }

    fun containsMatchIn(handle: Long, text: String): MatchResult {
        if (!available || handle == 0L) return MatchResult.UNAVAILABLE

        val result = try {
            nativeMatches(handle, text)
        } catch (error: Throwable) {
            return MatchResult.UNAVAILABLE
        }

        return when (result) {
            1 -> MatchResult.MATCHED
            0 -> MatchResult.NO_MATCH
            -2 -> MatchResult.BUDGET_EXCEEDED
            else -> MatchResult.UNAVAILABLE
        }
    }

    /**
     * Scans every `\n`-separated line of [text] and returns the lines that matched, in one
     * call. The split matches a Kotlin list of lines joined with `\n`: a trailing newline is
     * the empty last line, and empty text is one empty line.
     *
     * null means the handle is unknown or the engine is unavailable.
     */
    /**
     * Leftmost-first match spans of [text] for the compiled [handle]: UTF-16 code-unit offsets
     * packed as `[count, start0, end0, start1, end1, ...]`, at most [maxMatches] of them.
     *
     * This is the span-producing sibling of [matches]: the highlight of a search no longer
     * re-runs `Regex.findAll` per rendered line, it reads the spans straight out of the linear
     * engine. null means the handle is unknown, the engine is unavailable or the work budget
     * ran out - the caller keeps its Kotlin regex then, so the highlight is never wrong.
     */
    fun findRanges(handle: Long, text: String, maxMatches: Int): IntArray? {
        if (!available || handle == 0L || maxMatches <= 0 || text.isEmpty()) return null

        return try {
            nativeFindRanges(handle, text, maxMatches)
        } catch (error: Throwable) {
            null
        }
    }

    fun scanLines(handle: Long, text: String): ScanResult? {
        if (!available || handle == 0L) return null

        val packed = try {
            nativeScan(handle, text)
        } catch (error: Throwable) {
            null
        } ?: return null

        if (packed.size < 4) return null

        // The native side reports an unknown handle as null, never as a status code inside the
        // array; only status 0 (ok) and 1 (budget exceeded) can appear here.
        val count = packed[2].coerceAtLeast(0).coerceAtMost(packed.size - 4)
        val matched = IntArray(count) { index -> packed[4 + index] }

        return ScanResult(
            stateCount = packed[1],
            matchedLines = matched,
            budgetExceededLine = packed[3],
        )
    }

    /**
     * Indices of the lines of [text] that contain [needle], in one native call, using the same
     * verdict as `String.contains(needle, ignoreCase)` (Java's 1:1 uppercase/lowercase folding,
     * so `ß` does not match an ASCII `s`).
     *
     * The line split matches [scanLines]. Returns null when the engine is unavailable, the
     * needle is empty, the text is too large or the call failed: the caller keeps its per-line
     * loop and the answer is the same.
     */
    fun scanContainsLines(text: String, needle: String, ignoreCase: Boolean): IntArray? {
        if (!available || needle.isEmpty()) return null

        val packed = try {
            nativeScanContains(text, needle, ignoreCase)
        } catch (error: Throwable) {
            null
        } ?: return null

        if (packed.isEmpty()) return null

        val count = packed[0].coerceAtLeast(0).coerceAtMost(packed.size - 1)

        return if (count == 0) IntArray(0) else packed.copyOfRange(1, 1 + count)
    }

    /**
     * Non-overlapping match ranges of [needle] in [text], packed as
     * `[start0, length0, start1, length1, ...]`, or null when the engine is unavailable or the
     * scan could not run (the caller falls back to the Kotlin `indexOf` loop).
     *
     * This is the Kotlin search-highlight loop `indexOf(query, index, ignoreCase)` +
     * `index += query.length` in one native pass; the folding rule matches
     * `String.regionMatches(ignoreCase)` exactly, so the highlights land on the same characters.
     */
    fun scanContainsRanges(
        text: String,
        needle: String,
        ignoreCase: Boolean,
        maxMatches: Int,
    ): IntArray? {
        if (!available || needle.isEmpty() || maxMatches <= 0) return null

        val packed = try {
            nativeScanContainsRanges(text, needle, ignoreCase, maxMatches)
        } catch (error: Throwable) {
            null
        } ?: return null

        // [count, ...pairs] - hand back the pairs only
        return if (packed.size <= 1) IntArray(0) else packed.copyOfRange(1, packed.size)
    }

    private external fun nativeScanContainsRanges(
        text: String,
        needle: String,
        ignoreCase: Boolean,
        maxMatches: Int,
    ): IntArray?

    /**
     * Parses every `\n`-separated line of [text] with the strict logcat fast path.
     *
     * Returns one entry per line (see [ParsedLine]) or null per line when the line is not in
     * that format; null overall when the engine is unavailable.
     */
    fun parseLines(text: String): Array<ParsedLine?>? {
        if (!available) return null

        val records = try {
            nativeParseLines(text)
        } catch (error: Throwable) {
            null
        } ?: return null

        val lines = records.size / PARSE_STRIDE

        return Array(lines) { index -> recordAt(records, index) }
    }

    /** Parses one line; null when the line is not in the strict format or native is missing. */
    fun parseLine(line: String): ParsedLine? {
        if (!available) return null

        val records = try {
            nativeParseLines(line)
        } catch (error: Throwable) {
            null
        } ?: return null

        if (records.size < PARSE_STRIDE) return null

        return recordAt(records, 0)
    }

    private fun recordAt(records: LongArray, index: Int): ParsedLine? {
        val base = index * PARSE_STRIDE

        if (base + PARSE_STRIDE > records.size) return null

        val dateAndTime = records[base]

        // -1 marks a line the strict parser does not recognise
        if (dateAndTime < 0L) return null

        return ParsedLine(
            dateAndTime = dateAndTime,
            uidStart = records[base + 1].toInt(),
            uidLength = records[base + 2].toInt(),
            pidStart = records[base + 3].toInt(),
            pidLength = records[base + 4].toInt(),
            tidStart = records[base + 5].toInt(),
            tidLength = records[base + 6].toInt(),
            level = records[base + 7].toInt(),
            tagStart = records[base + 8].toInt(),
            tagLength = records[base + 9].toInt(),
            contentStart = records[base + 10].toInt(),
            contentLength = records[base + 11].toInt(),
        )
    }
}
