package com.f0x1d.logfox.feature.notes.model

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

/** A log note as it appears in a list: both long fields cut to previews. */
data class LogNoteSummary(
    val id: Long,
    val logId: Long,
    val dateAndTime: Long,
    val level: LogLevel,
    val tag: String,
    val contentPreview: String,
    val contentLength: Int,
    val notePreview: String,
    val noteLength: Int,
    val createdAt: Long,
)
