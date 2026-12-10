package com.f0x1d.logfox.feature.database.api.entity

/**
 * A log note with both long fields truncated to a preview.
 *
 * [content] is a whole log line and [note] is what the user wrote about it; either can be large.
 * Listing them full-length (and then cutting the list down to a page in memory) meant reading all
 * of it out of SQLite for nothing.
 */
data class LogNoteSummaryEntity(
    val id: Long,
    val logId: Long,
    val dateAndTime: Long,
    val level: String,
    val tag: String,
    val contentPreview: String,
    val contentLength: Int,
    val notePreview: String,
    val noteLength: Int,
    val createdAt: Long,
)
