package com.f0x1d.logfox.feature.notes.data

import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.notes.model.LogNote

internal fun LogNoteEntity.toModel() = LogNote(
    id = id,
    logId = logId,
    dateAndTime = dateAndTime,
    // Unknown names (a level removed in a future build) fall back to INFO instead of throwing
    level = runCatching { LogLevel.valueOf(level) }.getOrDefault(LogLevel.INFO),
    tag = tag,
    content = content,
    note = note,
    createdAt = createdAt,
)
