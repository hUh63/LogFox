package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

/**
 * Fields parsed out of one `logcat -v uid -v epoch` line.
 *
 * Kept separate from [com.f0x1d.logfox.feature.logging.api.model.LogLine] because
 * `packageName` needs a `PackageManager` lookup; this part is pure and unit-testable.
 */
internal data class ParsedLogLine(
    val dateAndTime: Long,
    val uid: String,
    val pid: String,
    val tid: String,
    val level: LogLevel,
    val tag: String,
    val content: String,
)

/**
 * Hand-written parser for the one format this app actually requests.
 *
 * `LoggingRepository.command()` is `logcat -b main,system,crash -v uid -v epoch` (plus an
 * optional `--pid=<pid>`); the buffer
 * selection does not change the line format, the `-v uid -v epoch` pair does, i.e.
 *
 * ```
 * 1701850000.123456789 10234 1234 5678 I Tag: message
 * ```
 *
 * Parsing that with two regular expressions per line (plus `groupValues`, which allocates a
 * list of eight strings) dominated the collection path: at a few thousand lines per second it
 * was the single most expensive thing the app did. This parser walks the string once, cuts
 * only the fields it needs and allocates nothing per line except those substrings.
 *
 * It is deliberately strict — exactly ten epoch digits, one-or-more spaces, `\S+` uid, numeric
 * pid/tid, a level letter and a `tag: content` tail — which is the same language as
 * `RELAXED_LOG_REGEX`. Anything it does not recognise returns null and the caller falls back
 * to the regular expressions, so unusual formats keep working.
 */
internal object LogLineFastParser {

    private const val EPOCH_DIGITS = 10
    private const val MAX_FRACTION_DIGITS = 9
    private const val MAX_UID_LENGTH = 32
    private const val MAX_NUMBER_LENGTH = 10
    private const val MIN_LINE_LENGTH = 20

    fun parse(line: String): ParsedLogLine? {
        val length = line.length

        if (length < MIN_LINE_LENGTH) return null

        var index = 0

        // ---- epoch seconds: exactly ten digits ------------------------------------------
        var seconds = 0L

        repeat(EPOCH_DIGITS) {
            if (index >= length) return null

            val digit = line[index].digitValue() ?: return null

            seconds = seconds * 10 + digit
            index++
        }

        // ---- optional fraction, first three digits are milliseconds ----------------------
        var millis = 0L

        if (index < length && line[index] == '.') {
            index++

            var fractionDigits = 0

            while (fractionDigits < MAX_FRACTION_DIGITS && index < length) {
                val digit = line[index].digitValue() ?: break

                if (fractionDigits < 3) millis = millis * 10 + digit

                fractionDigits++
                index++
            }

            if (fractionDigits == 0) return null

            // ".5" is 500 ms, not 5 ms
            repeat(3 - minOf(fractionDigits, 3)) { millis *= 10 }
        }

        // ---- uid -------------------------------------------------------------------------
        index = indexAfterSpaces(line, index) ?: return null

        val uidStart = index

        while (index < length && line[index] != ' ') {
            index++

            if (index - uidStart > MAX_UID_LENGTH) return null
        }

        if (index == uidStart) return null

        val uid = line.substring(uidStart, index)

        // ---- pid / tid -------------------------------------------------------------------
        index = indexAfterSpaces(line, index) ?: return null

        val pidEnd = numberEnd(line, index) ?: return null
        val pid = line.substring(index, pidEnd)
        index = pidEnd

        index = indexAfterSpaces(line, index) ?: return null

        val tidEnd = numberEnd(line, index) ?: return null
        val tid = line.substring(index, tidEnd)
        index = tidEnd

        // ---- level -----------------------------------------------------------------------
        index = indexAfterSpaces(line, index) ?: return null

        if (index >= length) return null

        val level = levelOf(line[index]) ?: return null
        index++

        // ---- tag: content ----------------------------------------------------------------
        index = indexAfterSpaces(line, index) ?: return null

        val colon = line.indexOf(':', index)

        // A blank tag is a real record: logcat prints `I : message` when the tag is empty
        // (a raw `__android_log_write` from a shell tool, e.g. an iptables dump). The regex
        // fallback already accepted it through the padding space (and trimmed the tag to ""),
        // only this fast path rejected it - so those lines were treated as continuation text
        // of the previous record. A line with no colon at all is still not a record.
        if (colon < 0) return null

        // logcat pads the tag to 8 characters ("Tag     : ..."), and the regex path trims it;
        // without trimEnd the padding ended up in the model, the formatted line, exports and
        // tag filters created from a line.
        //
        // The end is found before slicing (backwards scan, same result as trimEnd): slicing
        // first allocated the padded tag and then a second String for the trimmed copy, on
        // every line of the fast path.
        var tagEnd = colon

        while (tagEnd > index && line[tagEnd - 1].isWhitespace()) tagEnd--

        val tag = line.substring(index, tagEnd)

        var contentStart = colon + 1

        // The spec has `: ` with a single optional space
        if (contentStart < length && line[contentStart] == ' ') contentStart++

        val content = if (contentStart < length) line.substring(contentStart) else ""

        return ParsedLogLine(
            dateAndTime = seconds * 1000 + millis,
            uid = uid,
            pid = pid,
            tid = tid,
            level = level,
            tag = tag,
            content = content,
        )
    }

    /** Skips one or more spaces; null when there is no space or the line ends. */
    private fun indexAfterSpaces(line: String, from: Int): Int? {
        if (from >= line.length || line[from] != ' ') return null

        var index = from

        while (index < line.length && line[index] == ' ') index++

        return if (index < line.length) index else null
    }

    /** Index right after a run of 1..10 digits, or null when there is none. */
    private fun numberEnd(line: String, from: Int): Int? {
        if (from >= line.length) return null

        var index = from

        while (index < line.length && line[index] in '0'..'9') {
            index++

            if (index - from > MAX_NUMBER_LENGTH) return null
        }

        return if (index == from) null else index
    }

    private fun Char.digitValue(): Long? = if (this in '0'..'9') (this - '0').toLong() else null

    private fun levelOf(letter: Char): LogLevel? = when (letter) {
        'V' -> LogLevel.VERBOSE
        'D' -> LogLevel.DEBUG
        'I' -> LogLevel.INFO
        'W' -> LogLevel.WARNING
        'E' -> LogLevel.ERROR
        'F' -> LogLevel.FATAL
        'S' -> LogLevel.SILENT

        // ASSERT has no enum entry; it is at least as severe as FATAL
        'A' -> LogLevel.FATAL

        else -> null
    }
}
