package com.f0x1d.logfox.feature.database.impl.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "LogNote",
    indices = [Index("created_at")],
)
internal data class LogNoteRoomEntity(
    @ColumnInfo(name = "log_id") val logId: Long,
    @ColumnInfo(name = "date_and_time") val dateAndTime: Long,
    @ColumnInfo(name = "level") val level: String,
    @ColumnInfo(name = "tag") val tag: String,
    @ColumnInfo(name = "content") val content: String,
    @ColumnInfo(name = "note") val note: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
)
