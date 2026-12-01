package com.f0x1d.logfox.feature.database.api.entity

/**
 * A user note attached to a single log line.
 *
 * The log line itself is snapshotted (level / tag / content / time) because the in-memory
 * buffer keeps rotating: by the time the user opens the note again, the original line is
 * usually gone.
 */
data class LogNoteEntity(
    val id: Long = 0,
    val logId: Long,
    val dateAndTime: Long,
    val level: String,
    val tag: String,
    val content: String,
    val note: String,
    val createdAt: Long,
)
