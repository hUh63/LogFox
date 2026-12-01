package com.f0x1d.logfox.feature.notes.model

import com.f0x1d.logfox.feature.logging.api.model.LogLevel

/** A note attached to one log line; the line itself is snapshotted at creation time. */
data class LogNote(
    val id: Long,
    val logId: Long,
    val dateAndTime: Long,
    val level: LogLevel,
    val tag: String,
    val content: String,
    val note: String,
    val createdAt: Long,
)
