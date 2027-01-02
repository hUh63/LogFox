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

    // SimpleDateFormat is neither thread-safe nor cheap to construct: a row of the list
    // formatted its time with a freshly parsed pattern on every bind. One formatter per thread
    // (they are only touched from the main thread today, but the adapter/dialog split does not
    // guarantee that) keeps it safe without a lock on every row.
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    }
    private val clockFormat = ThreadLocal.withInitial {
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
    }
    private val dateTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    }

    /** `HH:mm:ss.SSS`, for a row of the list. */
    fun time(timestampMs: Long): String = timeFormat.get()!!.format(Date(timestampMs))

    /** `MM-dd HH:mm:ss`, for the range line of the summary. */
    fun clock(timestampMs: Long): String = clockFormat.get()!!.format(Date(timestampMs))

    /** `yyyy-MM-dd HH:mm:ss`, for the detail dialog. */
    fun dateTime(timestampMs: Long): String = dateTimeFormat.get()!!.format(Date(timestampMs))
}
