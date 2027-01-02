package com.f0x1d.logfox.feature.database.impl.mapper

import com.f0x1d.logfox.feature.database.api.entity.AppCrashEntity
import com.f0x1d.logfox.feature.database.impl.entity.AppCrashRoomEntity

// Whole-row copy: both directions must carry the legacy `log` column or an `@Update` on
// a row migrated by an older build would silently blank it.
@Suppress("DEPRECATION")
internal fun AppCrashRoomEntity.toData() = AppCrashEntity(
    id = id,
    appName = appName,
    packageName = packageName,
    crashType = crashType,
    dateAndTime = dateAndTime,
    log = log,
    logFile = logFile,
    logDumpFile = logDumpFile,
    isDeleted = isDeleted,
    deletedTime = deletedTime,
)

@Suppress("DEPRECATION")
internal fun AppCrashEntity.toRoom() = AppCrashRoomEntity(
    id = id,
    appName = appName,
    packageName = packageName,
    crashType = crashType,
    dateAndTime = dateAndTime,
    log = log,
    logFile = logFile,
    logDumpFile = logDumpFile,
    isDeleted = isDeleted,
    deletedTime = deletedTime,
)
