package com.f0x1d.logfox.feature.notes.ui

import android.text.format.DateUtils

/**
 * "5 minutes ago" for [time], relative to [now].
 *
 * The reference time is a parameter on purpose: formatting used to read
 * `System.currentTimeMillis()` inside the adapter's `onBindViewHolder`, so every bind produced a
 * new string (and a new RelativeDateTimeCache entry inside the framework) while the *result*
 * stayed frozen at whenever the row had been bound. The list now passes a reference time that
 * only changes once a minute.
 */
internal fun formatRelativeTime(time: Long, now: Long = System.currentTimeMillis()): String {
    if (time <= 0L) return ""

    return DateUtils.getRelativeTimeSpanString(
        time,
        now,
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()
}
