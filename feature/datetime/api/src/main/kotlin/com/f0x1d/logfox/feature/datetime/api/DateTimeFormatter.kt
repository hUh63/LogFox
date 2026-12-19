package com.f0x1d.logfox.feature.datetime.api

interface DateTimeFormatter {
    fun formatDate(time: Long): String
    fun formatTime(time: Long): String

    fun formatForExport(time: Long): String

    /**
     * Changes whenever the date/time format settings change, so list mappers can cache
     * formatted dates across renders (every search keystroke re-maps the whole list) without
     * serving stale strings after a format change.
     */
    val formatKey: String get() = ""
}
