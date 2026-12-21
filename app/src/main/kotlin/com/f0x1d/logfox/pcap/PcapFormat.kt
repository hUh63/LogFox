package com.f0x1d.logfox.pcap

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Formatting shared by the import screen, its rows and the detail dialog. */
internal object PcapFormat {

    fun bytes(count: Long): String = when {
        count >= 1024L * 1024L ->
            String.format(Locale.ROOT, "%.1f MB", count / (1024.0 * 1024.0))

        count >= 1024L -> String.format(Locale.ROOT, "%.1f KB", count / 1024.0)

        else -> "$count B"
    }

    /** `HH:mm:ss.SSS`, for a row of the list. */
    fun time(timestampMs: Long): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(timestampMs))

    /** `MM-dd HH:mm:ss`, for the range line of the summary. */
    fun clock(timestampMs: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))

    /** `yyyy-MM-dd HH:mm:ss`, for the detail dialog. */
    fun dateTime(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date(timestampMs))
}
