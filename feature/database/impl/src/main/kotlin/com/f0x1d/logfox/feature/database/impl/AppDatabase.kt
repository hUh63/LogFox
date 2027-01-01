package com.f0x1d.logfox.feature.database.impl

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.f0x1d.logfox.feature.database.impl.data.dao.AppCrashDao
import com.f0x1d.logfox.feature.database.impl.data.dao.DisabledAppDao
import com.f0x1d.logfox.feature.database.impl.data.dao.LogNoteDao
import com.f0x1d.logfox.feature.database.impl.data.dao.LogRecordingDao
import com.f0x1d.logfox.feature.database.impl.data.dao.NoteDao
import com.f0x1d.logfox.feature.database.impl.data.dao.UserFilterDao
import com.f0x1d.logfox.feature.database.impl.entity.AllowedLevelsConverter
import com.f0x1d.logfox.feature.database.impl.entity.AppCrashRoomEntity
import com.f0x1d.logfox.feature.database.impl.entity.CrashTypeConverter
import com.f0x1d.logfox.feature.database.impl.entity.DisabledAppRoomEntity
import com.f0x1d.logfox.feature.database.impl.entity.FileConverter
import com.f0x1d.logfox.feature.database.impl.entity.LogNoteRoomEntity
import com.f0x1d.logfox.feature.database.impl.entity.LogRecordingRoomEntity
import com.f0x1d.logfox.feature.database.impl.entity.NoteRoomEntity
import com.f0x1d.logfox.feature.database.impl.entity.UserFilterRoomEntity

/**
 * The app database.
 *
 * Schema version 1 is the *current* schema: the 21 historical migrations (v2..v22) were
 * dropped together with the "upgrade any old database" promise. An existing database of an
 * older version is recreated destructively by [com.f0x1d.logfox.feature.database.impl.di.RoomModule]
 * instead of running ~15 migration steps whose result was never the schema the entities
 * declare (the schema json files only ever covered v7..v17 of an older package name).
 */
@Database(
    entities = [
        AppCrashRoomEntity::class,
        LogRecordingRoomEntity::class,
        UserFilterRoomEntity::class,
        DisabledAppRoomEntity::class,
        LogNoteRoomEntity::class,
        NoteRoomEntity::class,
    ],
    version = 1,
)
@TypeConverters(
    CrashTypeConverter::class,
    AllowedLevelsConverter::class,
    FileConverter::class,
)
internal abstract class AppDatabase : RoomDatabase() {

    abstract fun appCrashes(): AppCrashDao
    abstract fun logRecordings(): LogRecordingDao
    abstract fun logNotes(): LogNoteDao

    abstract fun notes(): NoteDao

    abstract fun userFilters(): UserFilterDao
    abstract fun disabledApps(): DisabledAppDao
}
