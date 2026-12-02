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
         * read_logs nor ask get_log_line for a line it just saw.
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

        /** `#123 ` prefix shared by every textual representation of a line. */
        fun appendId(builder: StringBuilder, id: Long) {
            builder.append('#').append(id).append(' ')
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
