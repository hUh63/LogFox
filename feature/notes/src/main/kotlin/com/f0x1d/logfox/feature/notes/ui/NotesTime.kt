package com.f0x1d.logfox.feature.notes.ui

import android.content.Context
import android.text.format.DateUtils

internal fun formatRelativeTime(context: Context, time: Long): String {
    if (time <= 0L) return ""

    return DateUtils.getRelativeTimeSpanString(
        time,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()
}
