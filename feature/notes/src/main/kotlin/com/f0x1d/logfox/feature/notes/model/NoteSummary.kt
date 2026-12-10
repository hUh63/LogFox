package com.f0x1d.logfox.feature.notes.model

/** A note as it appears in a list: body cut to [preview], with its real [bodyLength]. */
data class NoteSummary(
    val id: Long,
    val title: String,
    val preview: String,
    val bodyLength: Int,
    val createdAt: Long,
    val updatedAt: Long,
)
