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

    fun formatOriginal(
        values: ShowLogValues,
        formatDate: (Long) -> String = { Date(it).toLocaleString() },
        formatTime: (Long) -> String = { Date(it).toLocaleString() },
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
            if (tag) {
                append(this@LogLine.tag)
                if (content) append(": ")
            }
            if (content) append(this@LogLine.content)
        }
    }
}
