package com.f0x1d.logfox.feature.notes.data

import com.f0x1d.logfox.feature.database.api.entity.NoteEntity
import com.f0x1d.logfox.feature.notes.model.Note

internal fun NoteEntity.toModel() = Note(
    id = id,
    title = title,
    body = body,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
