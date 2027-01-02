package com.f0x1d.logfox.feature.crashes.api.diagnosis

import com.f0x1d.logfox.nativebridge.LogFoxNative
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志分析入口：把一段原始日志文本变成一份 [CrashAnalysis]。
 *
 * 移植自 CrashLens 1.5.8 的 `CrashParser`（触发词 / 取帧 / headline 规则）+ 串起 [CrashDiagnoser] 与
 * [CrashTranslator]。纯 Kotlin，无 Android 依赖，可安全地在后台线程调用。
 *
 * 行前缀兼容范围：
 * - LogFox 自己落盘的 `logcat -v uid -v epoch`：`1701850000.123 10234 1234 5678 E AndroidRuntime: msg`
 * - epoch + threadtime：`1701850000.123  1234  5678 E AndroidRuntime: msg`
 * - 标准 threadtime：`12-20 02:47:12.123  1234  5678 E AndroidRuntime: msg`
 * - threadtime + uid：`12-20 02:47:12.123  10123  1234  5678 E AndroidRuntime: msg`
 * - brief：`E AndroidRuntime: msg` / `E/AndroidRuntime( 1234): msg`
 * - 其它「多字段前缀 + TAG: 正文」的行（前缀里带数字、≥3 段）
 * - 完全无前缀的原始堆栈行（多行日志被合并成一行写盘时，续行就是这种）
 */
object CrashLogAnalyzer {

    /** Java 堆栈帧上限（原实现 `CrashParser.build` 的 120）。 */
    const val MAX_JAVA_FRAMES: Int = 120

    /** Native 堆栈帧上限（原实现 `CrashParser.build` 的 160）。 */
    const val MAX_NATIVE_FRAMES: Int = 160

    /** 参与分析的输入上限：超长日志只截取崩溃起点附近的一段，避免 UI 卡顿。 */
    private const val MAX_INPUT_CHARS: Int = 1_000_000

    /** 存进 [ParsedCrashEvent.raw] 的原始文本上限（报告里会整段落进去）。 */
    private const val MAX_RAW_CHARS: Int = 128_000

    /** 截取崩溃段时向前多留的上下文。 */
    private const val FOCUS_LOOKBACK_CHARS: Int = 4_096

    private val processRegex = Regex("""Process:\s*([^\s,]+)\s*,\s*PID:\s*(\d+)""")
    private val anrInRegex = Regex("""ANR in\s+([\w.:$]+)""")
    /** Only a standalone ANR `PID: 1234` line, never an arbitrary `"PID: "` in log text. */
    private val pidRegex = Regex("""^PID:\s*(\d+)\s*$""")
    /** Native tombstone `pid: 1234, tid: 5678, name: ...`. */
    private val nativePidRegex = Regex("""^pid:\s*(\d+)""")
    private val signalRegex = Regex("""Fatal signal (\d+).*?\(([A-Z0-9_]+)\)""")
    private val logFoxPackageRegex = Regex(""">>>\s*([\w.:$]+)\s*<<<""")
    private val javaFrameRegex = Regex("""^\s*at\s+.+""")
    private val nativeFrameRegex = Regex("""^\s*#\d+\s+pc\s+.*""")
    private val exceptionClassRegex = Regex("""^[\p{L}\p{N}_$.]+$""")

    /** A complete Java stack frame body (`at com.foo.Bar.baz(Bar.kt:12)`)，方法名允许 `-`（D8 合成方法）。 */
    private val javaFrameBodyRegex = Regex("""^at\s+[\p{L}\p{N}_$.\-<>]+\.[\p{L}\p{N}_$\-<>]+\(.*\)$""")

    // ── 行前缀（越具体的排在越前面） ────────────────────────────────────────────

    /** epoch + uid + pid + tid + level + tag: body */
    private val epochUidPrefix = Regex(
        """^\d{9,}(?:\.\d{1,9})?\s+\S{1,32}\s+\d{1,10}\s+\d{1,10}\s+[VDIWEFAS]\s+(.*?):\s?([\s\S]*)$""",
    )

    /** epoch + pid + tid + level + tag: body */
    private val epochPrefix = Regex(
        """^\d{9,}(?:\.\d{1,9})?\s+\d{1,10}\s+\d{1,10}\s+[VDIWEFAS]\s+(.*?):\s?([\s\S]*)$""",
    )

    /** threadtime + uid: `MM-DD HH:MM:SS.mmm UID PID TID L TAG: body` */
    private val threadTimeUidPrefix = Regex(
        """^\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+\s+\S{1,32}\s+\d{1,10}\s+\d{1,10}\s+[VDIWEFAS]\s+(.*?):\s?([\s\S]*)$""",
    )

    /** threadtime: `MM-DD HH:MM:SS.mmm PID TID L TAG: body` */
    private val threadTimePrefix = Regex(
        """^\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+\s+\d{1,10}\s+\d{1,10}\s+[VDIWEFAS]\s+(.*?):\s?([\s\S]*)$""",
    )

    /** brief: `E AndroidRuntime: body` */
    private val briefPrefix = Regex("""^\s*[VDIWEFAS]\s+[^\s:]{1,64}:(?:\s([\s\S]*))?$""")

    /** threadtime brief: `E/AndroidRuntime( 1234): body` */
    private val briefPidPrefix = Regex("""^\s*[VDIWEFAS]/[^(:]{1,64}\(\s*\d+\):(?:\s([\s\S]*))?$""")

    // Prefix-only PID extractors: never look into the log body.
    private val epochUidPidPrefix = Regex("""^\d{9,}(?:\.\d{1,9})?\s+\S{1,32}\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val epochPidPrefix = Regex("""^\d{9,}(?:\.\d{1,9})?\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val threadTimeUidPidPrefix = Regex("""^\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+\s+\S{1,32}\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val threadTimePidPrefix = Regex("""^\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+\s+(\d{1,10})\s+\d{1,10}\s+[VDIWEFAS]\s+""")
    private val briefPidNumber = Regex("""^\s*[VDIWEFAS]/[^(:]{1,64}\(\s*(\d+)\):""")

    private val threadTimeStampRegex = Regex("""^(\d\d-\d\d)\s+(\d\d:\d\d:\d\d)\.\d+""")
    private val epochStampRegex = Regex("""^(\d{10})(?:\.(\d{1,9}))?""")

    private val crashMarkers = listOf("FATAL EXCEPTION", "ANR in ", "Fatal signal", "*** *** ***")

    /** Markers that start a different crash/log section inside the focused window. */
    private val sectionMarkers = listOf("FATAL EXCEPTION", "ANR in ", "--------- beginning of")

    /** The crash marker selected by [focusSegment] and its type. */
    private class FocusMarker(val index: Int, val marker: String) {
        val kind: CrashKind = when (marker) {
            "FATAL EXCEPTION" -> CrashKind.JAVA
            "ANR in " -> CrashKind.ANR
            else -> CrashKind.NATIVE // "Fatal signal" or "*** *** ***"
        }
    }

    /**
     * 分析一段崩溃日志。
     *
     * 解析不出任何内容（没有异常名、没有堆栈、没有 Caused by、也没有 ANR/Native 标记）时返回
     * [CrashAnalysis.EMPTY]，其 `hasContent` 为 false。
     */
    fun analyze(rawLog: String): CrashAnalysis {
        if (rawLog.isBlank()) return CrashAnalysis.EMPTY

        // parseEvent focuses the segment itself; focusing here too scanned up to 1 MB twice
        val event = parseEvent(rawLog)
        if (!event.hasContent) return CrashAnalysis.EMPTY

        // frames / summary are computed once and handed to full(): it used to recompute both
        // (a second pass of frame translation and a second summary) and throw the result away
        val frames = CrashTranslator.rows(event)
        val summary = CrashTranslator.summary(event, detailed = true)

        return CrashAnalysis(
            event = event,
            diagnosis = CrashDiagnoser.diagnose(event),
            frames = frames,
            headlineText = CrashTranslator.headlineText(event),
            summary = summary,
            translation = CrashTranslator.full(
                event,
                detailed = true,
                frameRows = frames,
                summaryText = summary,
            ),
            causes = CrashTranslator.translateCauses(event),
        )
    }

    /**
     * 只做解析、不做诊断（对应 CrashLens `CrashParser.parseBlock`）。
     *
     * 解析结果永远非 null，是否真的有内容看 [ParsedCrashEvent.hasContent]。
     */
    fun parseEvent(rawLog: String): ParsedCrashEvent {
        if (rawLog.isBlank()) return ParsedCrashEvent()

        // focusSegment also reports the marker it cut around: the four `lastIndexOf` scans of
        // findFocusMarker over a multi-MB log ran a second time on the segment, where the
        // marker can only be the same one at `index - start`.
        val segment = focusSegment(rawLog)
        val text = segment.text
        val focus = segment.marker

        // One native pass annotates every line of the dump: prefix body start plus blank /
        // Java-frame / native-frame / exception-class flags. The four loops below consume that
        // table instead of making one JNI call (and trying several regexes) per line each.
        val lineScan = CrashLineScan.of(text)
        var kind = focus?.kind ?: CrashKind.UNKNOWN
        val focusLineStart = if (focus == null) 0 else text.lastIndexOf('\n', focus.index) + 1
        val focusLineEnd = if (focus == null) {
            -1
        } else {
            val nl = text.indexOf('\n', focusLineStart)
            if (nl < 0) text.length else nl
        }

        // A native tombstone prints "Fatal signal ..." a few lines before the
        // "*** *** ***" separator. Pull the signal line into the block so headline,
        // message and backtrace come from the same crash.
        val blockStart = if (focus != null && focus.marker == "*** *** ***") {
            val signal = text.lastIndexOf("Fatal signal", focusLineStart - 1)
            val between = if (signal >= 0) text.substring(maxOf(0, signal), focusLineStart) else ""
            if (signal >= 0 && signal >= focusLineStart - FOCUS_LOOKBACK_CHARS &&
                sectionMarkers.none { it in between }
            ) {
                text.lastIndexOf('\n', signal) + 1
            } else {
                focusLineStart
            }
        } else {
            focusLineStart
        }
        val blockEnd = findBlockEnd(text, focus, focusLineStart)

        // ── 1. 包名 / PID / 线程（全部基于选中的目标崩溃块） ───────────────────
        val triggerLine = if (focus == null) "" else text.substring(focusLineStart, focusLineEnd)
        val prefixPid = prefixPidOf(triggerLine)

        val searchText = text.substring(if (focus == null) blockStart else focusLineStart, blockEnd)
        var packageName = ""
        var processPid = 0
        processRegex.find(searchText)?.let { match ->
            packageName = match.groupValues[1]
            processPid = match.groupValues[2].toIntOrNull() ?: 0
        }
        if (packageName.isEmpty()) {
            anrInRegex.find(searchText)?.let { match -> packageName = match.groupValues[1] }
        }
        if (packageName.isEmpty()) {
            logFoxPackageRegex.find(searchText)?.let { match ->
                val candidate = match.groupValues[1]
                if (candidate.isNotEmpty() && candidate != "unknown") packageName = candidate
            }
        }

        var anrPid = 0
        var nativePid = 0
        // Both regexes are anchored on the line body, and `PID:` / `pid:` occur in a couple of
        // lines of a whole dump. The plain `contains` gate is free (no allocation) and skips the
        // body extraction (a binary search into the scan table plus a substring) and two Regex
        // finds on every other line - this pass used to repeat the per-line work the main loop
        // below does, on every line of every ordinary Java crash.
        forEachLineInRange(text, blockStart, blockEnd) { lineStart, line ->
            if ((anrPid == 0 && line.contains("PID:")) ||
                (nativePid == 0 && line.contains("pid:"))
            ) {
                val body = bodyForLine(line, lineStart, lineScan).trim()
                if (anrPid == 0) {
                    pidRegex.find(body)?.let { anrPid = it.groupValues[1].toIntOrNull() ?: 0 }
                }
                if (nativePid == 0) {
                    nativePidRegex.find(body)?.let { nativePid = it.groupValues[1].toIntOrNull() ?: 0 }
                }
            }
            anrPid == 0 || nativePid == 0
        }
        val pid = when (kind) {
            CrashKind.JAVA -> firstNonZero(prefixPid, processPid, anrPid, nativePid)
            CrashKind.ANR -> firstNonZero(processPid, anrPid, prefixPid, nativePid)
            CrashKind.NATIVE -> firstNonZero(nativePid, prefixPid, processPid, anrPid)
            CrashKind.UNKNOWN -> firstNonZero(prefixPid, processPid, anrPid, nativePid)
        }

        var thread = "main"
        if (focus != null && focus.marker == "FATAL EXCEPTION") {
            val candidate = text.substring(focus.index + focus.marker.length, focusLineEnd)
                .take(200)
                .trimStart(':', ' ', '\t')
                .trim()
            if (candidate.isNotEmpty()) thread = candidate
        }

        // ── 2. 逐行取帧 / 异常链 / 异常行 ────────────────────────────────────
        var headline = when (kind) {
            CrashKind.ANR -> "应用无响应（ANR）"
            CrashKind.NATIVE -> "Native 崩溃"
            CrashKind.JAVA -> "Java 未捕获异常"
            CrashKind.UNKNOWN -> ""
        }
        var message = ""
        var exceptionLine = ""
        var deepestCause = ""
        // The last `Caused by:` that actually carries a message. Crash logs often end with a
        // bare `Caused by: java.lang.RuntimeException` (no message), and keeping only the very
        // last link hid the informative cause right above it.
        var meaningfulCause = ""

        val causes = mutableListOf<String>()
        val frames = mutableListOf<String>()

        // The prefix PID identifies the process that *printed* the lines. For a Java FATAL
        // that is the crashing process; for an ANR it is system_server while `PID:` in the
        // body names the hung app. Checking continuity against the printing PID keeps the
        // ANR trace intact while still stopping when another process starts logging.
        val writerPid = prefixPid

        forEachLineInRange(text, blockStart, blockEnd) { lineStart, line ->
            // The scan record answers both the writer-PID check and the frame flags: the
            // prefix PID arrives with the line in the native table (no regex finds and no
            // MatchResult allocation per line), and the same record's flags are reused below.
            val record = lineScan?.indexOf(lineStart) ?: -1

            // A prefix from another process means we left the target crash's stack section.
            // Only probed when there is a writer pid to compare against. The table PID is
            // used only when the standard prefix matched completely (body >= 0): the native
            // parse additionally requires the `Tag:` colon while the `prefixPidOf` regexes
            // do not, so a colon-less prefixed line falls back to the regexes and the result
            // matches the per-line path exactly.
            if (writerPid > 0) {
                val linePid = if (record >= 0 && lineScan!!.bodyStart(record) >= 0) {
                    lineScan.pid(record)
                } else {
                    prefixPidOf(line)
                }
                if (linePid > 0 && linePid != writerPid) return@forEachLineInRange false
            }

            val body = bodyForLine(line, lineStart, lineScan).trim()
            if (body.isEmpty()) return@forEachLineInRange true

            // Java's exception declaration comes AFTER the selected FATAL EXCEPTION marker.
            // An earlier SocketTimeoutException in the 4 KB pre-crash context must not replace
            // the real exception. ANR/NATIVE keep their own headline and message.
            if (exceptionLine.isEmpty() && (kind == CrashKind.JAVA || kind == CrashKind.UNKNOWN)) {
                val candidate = when {
                    focus == null -> body
                    lineStart == focusLineStart && focus.marker == "FATAL EXCEPTION" ->
                        line.substring((focus.index - lineStart) + focus.marker.length).trim()
                    lineStart > focus.index -> body
                    else -> ""
                }
                if (looksLikeExceptionLine(candidate)) exceptionLine = candidate
            }

            if (body.startsWith("Caused by:")) {
                val cause = body.substring(10).trim()
                deepestCause = cause
                causes += cause
                if (causeText(cause).isNotEmpty()) meaningfulCause = cause
            }

            // The single-pass flags are a superset of the two frame regexes: a clear flag
            // proves the regex cannot match, a set flag still runs the regex, so the result is
            // exactly the per-line path's (the record was already looked up above)
            val flags = if (record >= 0) lineScan!!.flags(record) else 0

            if ((record < 0 || (flags and CrashLineScan.FLAG_JAVA_FRAME) != 0) &&
                javaFrameRegex.containsMatchIn(body) && frames.size < MAX_JAVA_FRAMES
            ) {
                frames += body
            }
            if ((record < 0 || (flags and CrashLineScan.FLAG_NATIVE_FRAME) != 0) &&
                nativeFrameRegex.containsMatchIn(body) && frames.size < MAX_NATIVE_FRAMES
            ) {
                frames += body
            }

            if (body.startsWith("Reason:") && headline.startsWith("应用无响应")) {
                headline = "应用无响应（" + body.substring(7).trim() + "）"
            }
            true
        }

        // ── 3. 异常名 / 消息（ANR 与 Native 不被异常行覆盖） ───────────────────
        if (kind == CrashKind.JAVA || kind == CrashKind.UNKNOWN) {
            if (exceptionLine.isNotEmpty()) {
                val (exceptionClass, exceptionMessage) = splitExceptionLine(exceptionLine)
                if (exceptionClass.isNotEmpty()) headline = exceptionClass
                message = exceptionMessage
            }

            if ((headline.isEmpty() || headline == "Java 未捕获异常") && deepestCause.isNotEmpty()) {
                val (causeClass, causeMessage) = splitExceptionLine(deepestCause)
                if (causeClass.isNotEmpty()) headline = causeClass
                message = causeMessage
            }
        }

        val rootCause = meaningfulCause.ifEmpty { deepestCause }

        // ── 4. ANR 的 Reason / Native 的 signal ──────────────────────────────
        if (kind == CrashKind.ANR) {
            if (message.isEmpty()) {
                forEachLineInRange(text, blockStart, blockEnd) { lineStart, line ->
                    val body = bodyForLine(line, lineStart, lineScan).trim()
                    if (body.startsWith("Reason:")) {
                        message = body.substring(7).trim()
                        false
                    } else {
                        lineStart >= 0
                    }
                }
            }
            if (headline.startsWith("应用无响应（ANR）") && message.isNotEmpty()) {
                headline = "应用无响应（$message）"
            }
        }

        if (kind == CrashKind.NATIVE) {
            forEachLineInRange(text, blockStart, blockEnd) { lineStart, line ->
                val body = bodyForLine(line, lineStart, lineScan)
                if (!body.contains("Fatal signal")) return@forEachLineInRange true
                val match = signalRegex.find(body) ?: return@forEachLineInRange true
                message = "signal " + match.groupValues[1] + " / " + match.groupValues[2]
                headline = "Native 崩溃 " + match.groupValues[2] + "（signal " + match.groupValues[1] + "）"
                false
            }
        }

        // ── 5. 兜底分类：有堆栈或异常行就按 Java 崩溃处理（原实现 type 默认 0） ──
        if (kind == CrashKind.UNKNOWN && (frames.isNotEmpty() || exceptionLine.isNotEmpty() || causes.isNotEmpty())) {
            kind = CrashKind.JAVA
        }

        val truncatedText = truncateRaw(text)

        return ParsedCrashEvent(
            kind = kind,
            headline = headline,
            message = message,
            packageName = packageName,
            pid = pid,
            thread = thread,
            causes = causes.toList(),
            rootCause = rootCause,
            frames = frames.toList(),
            // Truncate once: the two calls allocated two ~256 KB copies of the same text
            raw = truncatedText,
            contextLog = truncatedText,
            timeText = extractTimeText(text),
        )
    }

    /**
     * 去掉一行日志的前缀，只留正文（CrashLens `CrashParser.body`，但兼容更多前缀格式）。
     *
     * 认不出的行原样返回（例如没有前缀的堆栈续行）。
     *
     * 首字符门控保证纯堆栈行（`at ...` / `#00 pc ...`）不会构造任何正则 Matcher；
     * 切分前缀时用下标扫描代替 `split(' ').filter`，结果与逐一尝试 6 条正则完全一致。
     */
    /**
     * [bodyOf] using the single-pass table when it knows the line: the prefix-stripped body
     * (exactly what the native `stripPrefixBodyStart` branch of [bodyOf] returns) without a JNI
     * call or a regex attempt.
     */
    private fun bodyForLine(line: String, lineStart: Int, scan: CrashLineScan?): String {
        if (scan != null) {
            val record = scan.indexOf(lineStart)

            if (record >= 0) {
                val relative = scan.bodyStart(record)

                if (relative in 0..line.length) return line.substring(relative)
            }
        }

        return bodyOf(line)
    }

    fun bodyOf(line: String): String {
        if (line.isEmpty()) return ""

        val cleaned = line.trimEnd('\r')
        if (cleaned.isEmpty()) return ""

        val first = cleaned[0]
        when {
            first in '0'..'9' -> {
                // The Rust prefix scanner answers the six standard formats in one linear scan
                // (the JNI call is cheaper than six regex attempts per line); the regexes stay
                // as the fallback when the library is missing
                val nativeStart = LogFoxNative.stripPrefixBodyStart(cleaned)
                if (nativeStart >= 0) return cleaned.substring(nativeStart)

                if (cleaned.length > 2 && cleaned[1] in '0'..'9' && cleaned[2] == '-') {
                    threadTimeUidPrefix.matchEntire(cleaned)?.let { return it.groupValues[2] }
                    threadTimePrefix.matchEntire(cleaned)?.let { return it.groupValues[2] }
                } else {
                    epochUidPrefix.matchEntire(cleaned)?.let { return it.groupValues[2] }
                    epochPrefix.matchEntire(cleaned)?.let { return it.groupValues[2] }
                }
            }
            // `^\s*[VDIWEFAS]` can only start with one of these characters.
            first in " \t\u000B\u000C\rVDIWEFAS" -> {
                val nativeStart = LogFoxNative.stripPrefixBodyStart(cleaned)
                if (nativeStart >= 0) return cleaned.substring(nativeStart)

                briefPrefix.matchEntire(cleaned)?.let { return it.groupValues[1] }
                briefPidPrefix.matchEntire(cleaned)?.let { return it.groupValues[1] }
            }
        }

        genericPrefixedBody(cleaned)?.let { return it }

        // Crash logs saved by LogFox are formatted according to the user's display settings
        // (date/time/pid/package/tag/content are each optional). With only tag+content enabled
        // a line reads `AndroidRuntime: java.lang.RuntimeException: ...`; without this step the
        // tag itself was taken for the exception class and no frame was recognized. Strip such
        // a leading `TAG: ` only when what follows really starts a crash body.
        stripFormattedPrefix(cleaned)?.let { return it }

        return cleaned
    }

    /**
     * 去掉格式化日志的前缀（可能是 `TAG: ` 或若干字段 + `TAG: `），只保留崩溃正文。
     *
     * 只在剩余部分确实像崩溃正文（异常声明 / `at` 帧 / `Caused by:` / `... N more` 等）时才剥，
     * 避免把普通日志里的冒号误当成分隔符。
     */
    private fun stripFormattedPrefix(line: String): String? {
        if (line.length < 12) return null

        var searchFrom = 0
        var attempts = 0
        while (attempts++ < 4) {
            val colon = line.indexOf(':', searchFrom)
            if (colon <= 0) return null
            if (colon > 96) return null
            searchFrom = colon + 1

            if (colon + 1 >= line.length || line[colon + 1] != ' ') continue

            val prefix = line.substring(0, colon)
            if (!looksLikeLogPrefix(prefix)) continue

            val rest = line.substring(colon + 2)
            if (looksLikeCrashBodyStart(rest)) return rest
        }
        return null
    }

    /** 冒号前的内容是否像日志前缀：最后一段是 tag 样式的标识符，多段时其中含数字字段。 */
    private fun looksLikeLogPrefix(prefix: String): Boolean {
        val n = prefix.length
        var count = 0
        var hasEarlierDigit = false
        var pendingHasDigit = false
        var lastToken = ""
        var i = 0
        while (i < n) {
            var j = i
            while (j < n && prefix[j] != ' ') j++
            if (j > i) {
                if (count > 0) hasEarlierDigit = hasEarlierDigit || pendingHasDigit
                pendingHasDigit = false
                var k = i
                while (k < j) {
                    if (prefix[k].isDigit()) {
                        pendingHasDigit = true
                        break
                    }
                    k++
                }
                lastToken = prefix.substring(i, j)
                count++
                if (count > 10) return false
            }
            i = j + 1
        }
        if (count == 0) return false
        if (!isTagLike(lastToken.trimEnd())) return false
        if (count == 1) return true
        return hasEarlierDigit
    }

    /** 剩余文本是否像崩溃正文的起点。 */
    private fun looksLikeCrashBodyStart(body: String): Boolean {
        val trimmed = body.trimStart()
        if (trimmed.isEmpty()) return false
        if (javaFrameBodyRegex.matches(trimmed)) return true
        if (trimmed.startsWith("Caused by:") || trimmed.startsWith("Suppressed:")) return true
        if (trimmed.startsWith("... ") && trimmed.endsWith(" more")) return true
        if (trimmed.startsWith("#") && trimmed.length > 1 && trimmed[1].isDigit()) return true
        if (trimmed.startsWith("FATAL EXCEPTION") || trimmed.startsWith("Process: ")) return true
        return looksLikeExceptionLine(trimmed)
    }

    /**
     * 通用剥壳：`<多字段前缀> TAG: 正文`。
     *
     * 需要同时满足：冒号出现在前 90 个字符内、冒号前至少 3 段、最后一段像 TAG（字母开头的标识符）、
     * 前缀第一段里带数字（时间戳 / pid / uid）。这样 `at com.foo.Bar.baz(Bar.kt:12)`、
     * `java.lang.NullPointerException: msg` 这类正文不会被误剥。
     */
    private fun genericPrefixedBody(line: String): String? {
        if (line.length < 16) return null

        val limit = minOf(line.length, 90)
        var colonIndex = -1
        var i = 0
        while (i < limit) {
            if (line[i] == ':') {
                colonIndex = i
                break
            }
            i++
        }
        if (colonIndex <= 0) return null

        val prefix = line.substring(0, colonIndex)
        val n = prefix.length
        var count = 0
        var firstHasDigit = false
        var lastToken = ""
        var tokenStart = 0
        while (tokenStart <= n) {
            var tokenEnd = tokenStart
            while (tokenEnd < n && prefix[tokenEnd] != ' ') tokenEnd++
            if (tokenEnd > tokenStart) {
                if (count == 0) {
                    var k = tokenStart
                    while (k < tokenEnd) {
                        if (prefix[k].isDigit()) {
                            firstHasDigit = true
                            break
                        }
                        k++
                    }
                }
                lastToken = prefix.substring(tokenStart, tokenEnd)
                count++
            }
            tokenStart = tokenEnd + 1
        }
        if (count < 3 || !firstHasDigit || !isTagLike(lastToken)) return null

        return line.substring(colonIndex + 1).trimStart(' ')
    }

    private fun isTagLike(token: String): Boolean {
        if (token.isEmpty() || token.length > 64) return false
        val first = token[0]
        if (!(first.isLetter() || first == '_')) return false
        return token.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '$' || it == '@' || it == '-' }
    }

    /** 这一行是不是异常声明行（`java.lang.NullPointerException: …`）。 */
    private fun looksLikeExceptionLine(body: String): Boolean {
        if (body.startsWith("at ") || body.startsWith("#") || body.startsWith("--")) return false
        if (body.startsWith("Caused by:") || body.startsWith("Suppressed:")) return false

        val colon = body.indexOf(':')
        val classToken = (if (colon > 0) body.substring(0, colon) else body).trim()
        if (classToken.isEmpty() || classToken.length > 160) return false
        if (!exceptionClassRegex.matches(classToken)) return false

        // A log tag (`AndroidRuntime`, `ActivityManager`, …) must never be accepted as the
        // exception class: only names that end like a throwable (or contain one) qualify.
        val simple = classToken.substringAfterLast('.')
        return simple.endsWith("Exception") ||
            simple.endsWith("Error") ||
            simple.endsWith("Throwable") ||
            simple.contains("Exception") ||
            simple.contains("Error")
    }

    /** 拆分 `java.lang.IllegalStateException: message` 成类名与消息（无冒号时消息为空）。 */
    private fun splitExceptionLine(line: String): Pair<String, String> {
        val colon = line.indexOf(':')
        if (colon <= 0) return line.trim() to ""
        val className = line.substring(0, colon).trim()
        val message = line.substring(colon + 1).trimStart(' ', '\t')
        return className to message
    }

    /** `Caused by:` 原文里冒号后面的消息部分（没有消息时为空串）。 */
    private fun causeText(cause: String): String {
        val colon = cause.indexOf(':')
        return if (colon <= 0) "" else cause.substring(colon + 1).trim()
    }

    /** 超长输入只保留崩溃起点附近的一段（找不到起点则取末尾一段）。 */
    private class FocusSegment(val text: String, val marker: FocusMarker?)

    private fun focusSegment(text: String): FocusSegment {
        val marker = findFocusMarker(text)

        if (text.length <= MAX_INPUT_CHARS) return FocusSegment(text, marker)

        val markerIndex = marker?.index ?: -1
        val start = if (markerIndex > 0) {
            maxOf(0, markerIndex - FOCUS_LOOKBACK_CHARS)
        } else {
            maxOf(0, text.length - MAX_INPUT_CHARS)
        }
        val end = minOf(text.length, start + MAX_INPUT_CHARS)

        // The marker is the last occurrence of every crash marker in the whole text, so no
        // marker follows it inside the window either: its position in the segment is exact.
        val markerInSegment = if (markerIndex < 0) {
            null
        } else {
            FocusMarker(markerIndex - start, marker!!.marker)
        }

        return FocusSegment(text.substring(start, end), markerInSegment)
    }

    /** 与 [focusSegment] 完全相同的触发词选取顺序（平局时按 crashMarkers 顺序）。 */
    private fun findFocusMarker(text: String): FocusMarker? {
        var bestIndex = -1
        var bestMarker: String? = null
        for (marker in crashMarkers) {
            val index = text.lastIndexOf(marker)
            if (index > bestIndex) {
                bestIndex = index
                bestMarker = marker
            }
        }
        return bestMarker?.let { FocusMarker(bestIndex, it) }
    }

    /** 目标崩溃块结束于下一处崩溃标记或 logcat 新缓冲区起点。 */
    private fun findBlockEnd(text: String, focus: FocusMarker?, focusLineStart: Int): Int {
        var pos = focusLineStart
        while (pos < text.length) {
            val nl = text.indexOf('\n', pos)
            val lineEnd = if (nl < 0) text.length else nl
            if (pos > focusLineStart && isBlockBoundary(text.substring(pos, lineEnd), focus?.kind)) {
                return pos
            }
            pos = lineEnd + 1
        }
        return text.length
    }

    private fun isBlockBoundary(line: String, kind: CrashKind?): Boolean {
        if (sectionMarkers.any { it in line }) return true
        // "*** *** ***" is part of a native tombstone, not the start of another crash.
        if (kind == CrashKind.NATIVE) return false
        return line.contains("Fatal signal") || line.contains("*** *** ***")
    }

    /** 从标准日志行首前缀取 PID；取不到返回 0，绝不扫描正文。 */
    private fun prefixPidOf(line: String): Int {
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

    private fun firstNonZero(vararg values: Int): Int {
        for (value in values) if (value > 0) return value
        return 0
    }

    /** 遍历 [start, end) 内的行；action 返回 false 时提前停止。 */
    private inline fun forEachLineInRange(
        text: String,
        start: Int,
        end: Int,
        action: (lineStart: Int, line: String) -> Boolean,
    ) {
        var pos = start
        while (pos < end) {
            val nl = text.indexOf('\n', pos)
            val lineEnd = if (nl < 0 || nl > end) end else nl
            if (!action(pos, text.substring(pos, lineEnd))) return
            pos = lineEnd + 1
        }
    }

    private fun truncateRaw(text: String): String {
        if (text.length <= MAX_RAW_CHARS) return text
        return text.substring(0, MAX_RAW_CHARS) + "\n…（日志过长，已截断）"
    }

    /** 从开头几行里抠出时间戳，转成 `MM-dd HH:mm:ss`；抠不到返回空串。 */
    private fun extractTimeText(text: String): String {
        var checked = 0
        for (line in text.lineSequence()) {
            if (checked++ > 64) break
            val trimmed = line.trimStart()
            if (trimmed.isEmpty()) continue

            threadTimeStampRegex.find(trimmed)?.let { match ->
                return match.groupValues[1] + " " + match.groupValues[2]
            }

            val epochMatch = epochStampRegex.find(trimmed)
            if (epochMatch != null && epochMatch.range.first == 0) {
                val seconds = epochMatch.groupValues[1].toLongOrNull() ?: continue
                val fraction = epochMatch.groupValues[2]
                val millis = if (fraction.isEmpty()) 0L else fraction.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                val format = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
                return format.format(Date(seconds * 1000 + millis))
            }
        }
        return ""
    }
}
