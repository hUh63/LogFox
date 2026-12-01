package com.f0x1d.logfox.feature.database.impl.mapper

import com.f0x1d.logfox.feature.database.api.entity.NoteEntity
import com.f0x1d.logfox.feature.database.impl.entity.NoteRoomEntity

internal fun NoteRoomEntity.toEntity() = NoteEntity(
    id = id,
    title = title,
    body = body,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun NoteEntity.toRoomEntity() = NoteRoomEntity(
    title = title,
    body = body,
    createdAt = createdAt,
    updatedAt = updatedAt,
    id = id,
)
