package com.f0x1d.logfox.feature.crashes.api.model

/**
 * One record of the system exit history (`ActivityManager.getHistoricalProcessExitReasons`,
 * Android 11 / API 30 and newer): why the system killed the app process, or why it left.
 *
 * [reasonLabel] is the human readable text belonging to [reasonCode] and [description] is the
 * free-form text the system attached to the record (usually empty).
 */
data class ProcessExitInfo(
    val timestamp: Long,
    val reasonCode: Int,
    val reasonLabel: String,
    val description: String?,
    val status: Int,
    val importance: Int,
    /** Name of the process the record belongs to (`com.example:remote`), empty when unknown. */
    val processName: String = "",
)
