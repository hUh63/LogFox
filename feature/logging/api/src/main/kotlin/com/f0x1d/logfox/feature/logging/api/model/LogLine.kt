package com.f0x1d.logfox.feature.logging.api.model

import com.f0x1d.logfox.core.recycler.Identifiable
import java.util.Date

data class LogLine(
    override val id: Long,
    val dateAndTime: Long,
    val uid: String,
    val pid: String,
    val tid: String,
    val packageName: String?,
    val level: LogLevel,
    val tag: String,
    val content: String,
    val originalContent: String,
) : Identifiable {

    /**
     * The (timestamp, content) compound resume cursor key: two records are the same only when
     * they happened in the same millisecond and carry the exact same logcat content.
     */
    fun sameRecordAs(other: LogLine): Boolean =
        dateAndTime == other.dateAndTime &&
            content == other.content &&
            originalContent == other.originalContent

    /**
     * @param includeLevel adds the severity letter in logcat's brief style (`E/Tag: message`).
     *
     * The on-screen list renders the level as its own badge, so the list text itself must not
     * repeat it; every text leaving the app (copy, share, export in display format, the crash
     * log context) does want it - without it a shared file (and even the clipboard) carried no
     * severity information at all. An empty tag (logcat prints one for a blank-tag
     * `__android_log_write`, e.g. an iptables dump) becomes `E: message` instead of a bare `: `.
     */
    fun formatOriginal(
        values: ShowLogValues,
        // `Date.toLocaleString()` is deprecated; this is the exact same call it forwards to
        // (`DateFormat.getDateTimeInstance(DEFAULT, DEFAULT)` with the default locale)
        formatDate: (Long) -> String = {
            java.text.DateFormat.getDateTimeInstance().format(Date(it))
        },
        formatTime: (Long) -> String = {
            java.text.DateFormat.getDateTimeInstance().format(Date(it))
        },
        includeLevel: Boolean = false,
    ): String = values.run {
        buildString {
            // Every part is appended as its own piece: `append(value + " ")` built a temporary
            // string per field, i.e. up to eight throw-away strings per line on the hot path
            if (date) append(formatDate(this@LogLine.dateAndTime)).append(' ')
            if (time) append(formatTime(this@LogLine.dateAndTime)).append(' ')
            if (uid) append(this@LogLine.uid).append(' ')
            if (pid) append(this@LogLine.pid).append(' ')
            if (tid) append(this@LogLine.tid).append(' ')
            if (packageName) {
                val linePackageName = this@LogLine.packageName

                if (linePackageName != null) append(linePackageName).append(' ')
            }
            // Level before the tag column, so the tag/content offsets computed from the end of
            // the text (LogsViewStateMapper.highlight) do not depend on it
            val levelLetter = if (includeLevel) this@LogLine.level.letter else ""
            if (tag) {
                val lineTag = this@LogLine.tag

                if (includeLevel) {
                    append(levelLetter)

                    if (lineTag.isNotEmpty()) {
                        append('/').append(lineTag)
                        if (content) append(": ")
                    } else if (content) {
                        // An empty tag becomes "E: message", not "E/: message"
                        append(": ")
                    }
                } else {
                    append(lineTag)
                    if (content) append(": ")
                }
            } else if (includeLevel) {
                append(levelLetter)

                if (content) append(": ")
            }
            if (content) append(this@LogLine.content)
        }
    }
}
