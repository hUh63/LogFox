package com.f0x1d.logfox.feature.notes.model

data class Note(
    val id: Long,
    val title: String,
    val body: String,
    val createdAt: Long,
    val updatedAt: Long,
)
