package com.f0x1d.logfox.feature.database.api.entity

/** A free-form troubleshooting note (not tied to a single log line). */
data class NoteEntity(
    val id: Long = 0,
    val title: String,
    val body: String,
    val createdAt: Long,
    val updatedAt: Long,
)
