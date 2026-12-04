package com.f0x1d.logfox.feature.database.impl.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Unique on purpose: "check then insert" let two screens disable the same package twice, and
// the plain index + REPLACE never fired, so duplicate rows reached the UI
@Entity(
    tableName = "DisabledApp",
    indices = [Index(value = ["package_name"], unique = true)],
)
internal data class DisabledAppRoomEntity(
    @ColumnInfo(name = "package_name") val packageName: String,
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
)
