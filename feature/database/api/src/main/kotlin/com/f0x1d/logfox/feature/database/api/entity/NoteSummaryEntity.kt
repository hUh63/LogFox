package com.f0x1d.logfox.feature.database.api.entity

/**
 * A note without its body: just enough to list it.
 *
 * The MCP `notes` tool used to read every row (body included) and then drop all but the first
 * 50 - a full-table read whose cost grew with the notes the user had, while only a page of them
 * was ever looked at. The body is truncated inside SQLite (`substr`) as well, so a note with
 * megabytes of text never even crosses into the JVM heap to be cut up there.
 */
data class NoteSummaryEntity(
    val id: Long,
    val title: String,
    val preview: String,
    val bodyLength: Int,
    val createdAt: Long,
    val updatedAt: Long,
)
