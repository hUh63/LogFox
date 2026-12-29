package com.f0x1d.logfox.mcp.api.model

import androidx.annotation.Keep
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.logging.api.model.LogLine

/**
 * Plain, serializable snapshot of a [LogLine] as exposed by the MCP server.
 *
 * Kept from R8 shrinking/renaming: the class is serialized by Gson, so its field
 * names are part of the wire format.
 */
@Keep
data class McpLogLine(
    val id: Long,
    val dateAndTime: Long,
    val uid: String,
    val pid: String,
    val tid: String,
    val packageName: String?,
    val level: LogLevel,
    val tag: String,
    val content: String,
) {

    fun format(): String = buildString {
        appendId(this, id)
        append(uid).append(' ')
        append(pid).append(' ')
        append(tid).append(' ')
        if (packageName != null) append(packageName).append(' ')
        append(level.letter).append('/').append(tag).append(": ").append(content)
    }

    companion object {
        /**
         * Appends the formatted line straight into [builder].
         *
         * Formatting through [format] allocates a StringBuilder plus a String per line; a
         * 2000-line response did that 4000 times for nothing.
         *
         * The line starts with `#id`: without it a caller can neither pass `since_id` back to
         * read_logs nor ask it to read a single line by id.
         */
        fun appendFormatted(builder: StringBuilder, logLine: LogLine) {
            appendId(builder, logLine.id)

            builder.append(logLine.uid).append(' ')
            builder.append(logLine.pid).append(' ')
            builder.append(logLine.tid).append(' ')

            val packageName = logLine.packageName
            if (packageName != null) builder.append(packageName).append(' ')

            builder
                .append(logLine.level.letter)
                .append('/')
                .append(logLine.tag)
                .append(": ")
                .append(logLine.content)
        }

        /**
         * Compact form: `#id [L] tag: content`.
         *
         * The full form repeats uid/pid/tid/package on every row, which is a third of the
         * payload for a request that only wanted to know what was logged - and an assistant
         * pays for those tokens twice (request and reply). The structured rows still carry
         * every field, so nothing is lost.
         */
        fun appendCompact(builder: StringBuilder, logLine: LogLine) {
            appendId(builder, logLine.id)

            builder.append('[').append(logLine.level.letter).append("] ")

            if (logLine.tag.isNotEmpty()) builder.append(logLine.tag).append(": ")

            builder.append(logLine.content)
        }

        /** `#123 ` prefix shared by every textual representation of a line. */
        fun appendId(builder: StringBuilder, id: Long) {
            builder.append('#').append(id).append(' ')
        }

        /**
         * Appends the JSON object for [logLine] directly.
         *
         * The `/logs` SSE stream used to allocate an [McpLogLine] per line and serialise it
         * through Gson (reflective adapter lookup per call). At a few thousand lines per
         * second that was the single most expensive thing the server did; this writes the
         * same wire shape into a reused builder with no object and no reflection.
         *
         * Field order and names match what Gson produced for [McpLogLine], so clients see
         * no difference.
         */
        fun appendJson(builder: StringBuilder, logLine: LogLine) {
            builder.append("{\"id\":").append(logLine.id)
            builder.append(",\"dateAndTime\":").append(logLine.dateAndTime)

            builder.append(",\"uid\":")
            appendJsonString(builder, logLine.uid)

            builder.append(",\"pid\":")
            appendJsonString(builder, logLine.pid)

            builder.append(",\"tid\":")
            appendJsonString(builder, logLine.tid)

            // Gson omits null fields by default; keep the exact same wire shape so a client
            // with a strict schema never sees a new "packageName": null it did not expect
            val packageName = logLine.packageName
            if (packageName != null) {
                builder.append(",\"packageName\":")
                appendJsonString(builder, packageName)
            }

            builder.append(",\"level\":")
            appendJsonString(builder, logLine.level.name)

            builder.append(",\"tag\":")
            appendJsonString(builder, logLine.tag)

            builder.append(",\"content\":")
            appendJsonString(builder, logLine.content)

            builder.append('}')
        }

        /**
         * JSON string escaping without allocating per character.
         *
         * Escapes exactly what the JSON spec requires (and what Gson did): quote,
         * backslash, and control characters. Everything else, including non-ASCII, is
         * copied as-is.
         */
        /**
         * Length of [value] once escaped the way [appendJsonString] writes it (quotes excluded).
         *
         * The response budget used raw `String.length`; control characters become 6-char
         * \u00XX escapes, so a payload of control characters was 6x larger on the wire.
         */
        fun jsonEscapedLength(value: String): Int {
            var extra = 0

            for (index in value.indices) {
                val char = value[index]

                when {
                    char == '"' || char == '\\' || char == '\n' || char == '\r' || char == '\t' ||
                        char == '\b' || char == '\u000C' -> extra += 1

                    // Gson keeps escaping the two JS line separators (html escaping is off, so
                    // '<', '>', '&', '=' and '\'' are written as-is now)
                    char.code == 0x2028 || char.code == 0x2029 -> extra += 5

                    char < ' ' -> extra += 5
                }
            }

            return value.length + extra
        }

        /**
         * Length of [value] once escaped the way [appendJsonString] writes it, measured in UTF-8
         * bytes instead of UTF-16 chars.
         *
         * The response budget used characters: a 256k-char payload of Chinese text or emoji is
         * up to 3 bytes per char on the wire (~1 MB), while the cap was written for ASCII. A
         * byte budget means the same thing for every language.
         *
         * Surrogate pairs (emoji) are counted as 3 + 3 bytes although UTF-8 encodes them in 4;
         * over-counting keeps the budget a real upper bound.
         */
        fun jsonEscapedUtf8Length(value: String): Int {
            var bytes = 0

            for (index in value.indices) {
                bytes += escapedUtf8Cost(value[index])
            }

            return bytes
        }

        /**
         * Escaped UTF-8 byte cost of `value[start until end]`, measured in place without
         * allocating a substring (lets formatters budget text line by line).
         */
        fun jsonEscapedUtf8Length(value: CharSequence, start: Int, end: Int): Int {
            var bytes = 0

            for (index in start until end) {
                bytes += escapedUtf8Cost(value[index])
            }

            return bytes
        }

        /** Wire cost of one character once escaped, shared by the two length helpers. */
        private fun escapedUtf8Cost(char: Char): Int = when {
            char == '"' || char == '\\' || char == '\n' || char == '\r' || char == '\t' ||
                char == '\b' || char == '\u000C' -> 2

            // Gson (html escaping disabled) only escapes the two JS line separators as \uXXXX
            char.code == 0x2028 || char.code == 0x2029 -> 6

            char < ' ' -> 6

            char.code < 0x80 -> 1
            char.code < 0x800 -> 2
            // One UTF-16 code unit (including one half of a surrogate pair) -> 3 bytes in
            // CountingWriter; a surrogate pair therefore costs 6, matching Gson's output.
            else -> 3
        }

        /**
         * How many characters of [value] fit into [budget] escaped UTF-8 bytes.
         *
         * One forward pass that stops at the first character that does not fit. The truncation
         * used to binary-search with `substring(0, mid)` and recount it on every step, which
         * allocated O(n log n) characters for a single over-budget response.
         *
         * A surrogate pair is never split: half an emoji is not valid UTF-8 and Gson would write
         * it as a lone escape.
         */
        fun prefixFittingEscapedUtf8Budget(value: String, budget: Int): Int {
            if (budget <= 0) return 0

            var bytes = 0
            val length = value.length

            for (index in 0 until length) {
                val char = value[index]
                val cost = escapedUtf8Cost(char)

                if (bytes + cost > budget) {
                    return if (index > 0 && char.isLowSurrogate() && value[index - 1].isHighSurrogate()) {
                        index - 1
                    } else {
                        index
                    }
                }

                bytes += cost
            }

            return length
        }

        fun appendJsonString(builder: StringBuilder, value: String) {
            builder.append('"')

            var copied = 0
            val length = value.length

            var index = 0

            while (index < length) {
                val char = value[index]
                val escape: String? = when (char) {
                    '"' -> "\\\""
                    '\\' -> "\\\\"
                    '\n' -> "\\n"
                    '\r' -> "\\r"
                    '\t' -> "\\t"
                    '\b' -> "\\b"
                    '\u000C' -> "\\f"
                    else -> null
                }

                if (escape != null) {
                    if (copied < index) builder.append(value, copied, index)

                    builder.append(escape)
                    copied = index + 1
                } else if (char < ' ') {
                    if (copied < index) builder.append(value, copied, index)

                    builder.append("\\u00")
                        .append(Character.forDigit(char.code shr 4, 16))
                        .append(Character.forDigit(char.code and 0xF, 16))
                    copied = index + 1
                } else if (char.code == 0x2028 || char.code == 0x2029) {
                    if (copied < index) builder.append(value, copied, index)

                    // Gson writes these two as \uXXXX escapes; keep the SSE wire format identical
                    builder.append("\\u202").append(Character.forDigit(char.code and 0xF, 16))
                    copied = index + 1
                }

                index++
            }

            if (copied < length) builder.append(value, copied, length)

            builder.append('"')
        }

        fun from(logLine: LogLine) = McpLogLine(
            id = logLine.id,
            dateAndTime = logLine.dateAndTime,
            uid = logLine.uid,
            pid = logLine.pid,
            tid = logLine.tid,
            packageName = logLine.packageName,
            level = logLine.level,
            tag = logLine.tag,
            content = logLine.content,
        )
    }
}
