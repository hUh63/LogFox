package com.f0x1d.logfox.feature.database.impl.mapper

import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.database.impl.entity.LogNoteRoomEntity

internal fun LogNoteRoomEntity.toEntity() = LogNoteEntity(
    id = id,
    logId = logId,
    dateAndTime = dateAndTime,
    level = level,
    tag = tag,
    content = content,
    note = note,
    createdAt = createdAt,
)

internal fun LogNoteEntity.toRoomEntity() = LogNoteRoomEntity(
    logId = logId,
    dateAndTime = dateAndTime,
    level = level,
    tag = tag,
    content = content,
    note = note,
    createdAt = createdAt,
    id = id,
)
