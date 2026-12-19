package com.f0x1d.logfox.feature.database.impl

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteColumn
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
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

@Database(
    entities = [
        AppCrashRoomEntity::class,
        LogRecordingRoomEntity::class,
        UserFilterRoomEntity::class,
        DisabledAppRoomEntity::class,
        LogNoteRoomEntity::class,
        NoteRoomEntity::class,
    ],
    version = 22,
    autoMigrations = [
        AutoMigration(
            from = 12,
            to = 13,
            spec = AppDatabase.Companion.AutoMigration12_13::class,
        ),
        AutoMigration(
            from = 13,
            to = 14,
        ),
        AutoMigration(
            from = 14,
            to = 15,
        ),
        AutoMigration(
            from = 15,
            to = 16,
        ),
        AutoMigration(
            from = 16,
            to = 17,
        ),
        AutoMigration(
            from = 17,
            to = 18,
        ),
        AutoMigration(
            from = 18,
            to = 19,
        ),
    ],
)
@TypeConverters(
    CrashTypeConverter::class,
    AllowedLevelsConverter::class,
    FileConverter::class,
)
internal abstract class AppDatabase : RoomDatabase() {

    companion object {
        val MIGRATION_2_3 = Migration(2, 3) {
            it.execSQL(
                "CREATE TABLE LogRecording(id INTEGER PRIMARY KEY ASC AUTOINCREMENT NOT NULL, date_and_time INTEGER NOT NULL, log TEXT NOT NULL)",
            )
        }
        val MIGRATION_3_4 = Migration(3, 4) {
            it.execSQL(
                "CREATE TABLE UserFilter(id INTEGER PRIMARY KEY ASC AUTOINCREMENT NOT NULL, " +
                    "allowed_levels TEXT NOT NULL, pid TEXT, tid TEXT, tag TEXT, content TEXT)",
            )
        }
        val MIGRATION_4_5 = Migration(4, 5) {
            it.execSQL("ALTER TABLE UserFilter ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")
        }
        val MIGRATION_5_6 = Migration(5, 6) {
            it.execSQL("DROP TABLE LogRecording")
            it.execSQL(
                "CREATE TABLE LogRecording(id INTEGER PRIMARY KEY ASC AUTOINCREMENT NOT NULL, date_and_time INTEGER NOT NULL, file TEXT NOT NULL)",
            )
        }
        val MIGRATION_6_7 = Migration(6, 7) {
            it.execSQL(
                "ALTER TABLE LogRecording ADD COLUMN title TEXT NOT NULL DEFAULT 'Recording'",
            )
        }
        val MIGRATION_7_8 = Migration(7, 8) {
            it.execSQL("ALTER TABLE UserFilter ADD COLUMN including INTEGER NOT NULL DEFAULT 1")
        }
        val MIGRATION_8_9 = Migration(8, 9) {
            it.execSQL("ALTER TABLE UserFilter ADD COLUMN uid TEXT")
            it.execSQL("ALTER TABLE UserFilter ADD COLUMN package_name TEXT")
        }
        val MIGRATION_9_10 = Migration(9, 10) {
            it.execSQL("ALTER TABLE AppCrash ADD COLUMN log_dump TEXT")
        }
        val MIGRATION_10_11 = Migration(10, 11) {
            it.execSQL("ALTER TABLE AppCrash ADD COLUMN log_dump_file TEXT")
        }
        val MIGRATION_11_12 = Migration(11, 12) {
            it.execSQL("CREATE INDEX index_AppCrash_date_and_time ON AppCrash(date_and_time)")
        }

        // Hand-written on purpose: AutoMigration(19, 20) would need 19.json next to the
        // sources, and only schemas up to 17 are checked in - a plain CREATE TABLE needs no
        // schema diff at compile time.
        val MIGRATION_19_20 = Migration(19, 20) {
            it.execSQL(
                "CREATE TABLE IF NOT EXISTS LogNote(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "log_id INTEGER NOT NULL, " +
                    "date_and_time INTEGER NOT NULL, " +
                    "level TEXT NOT NULL, " +
                    "tag TEXT NOT NULL, " +
                    "content TEXT NOT NULL, " +
                    "note TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL)",
            )
            it.execSQL("CREATE INDEX IF NOT EXISTS index_LogNote_created_at ON LogNote(created_at)")

            it.execSQL(
                "CREATE TABLE IF NOT EXISTS Note(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "title TEXT NOT NULL, " +
                    "body TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)",
            )
            it.execSQL("CREATE INDEX IF NOT EXISTS index_Note_updated_at ON Note(updated_at)")
        }

        // The old index was not unique, so duplicated packages could exist: collapse them onto
        // the lowest id before turning the index unique
        val MIGRATION_20_21 = Migration(20, 21) {
            it.execSQL(
                "DELETE FROM DisabledApp WHERE id NOT IN " +
                    "(SELECT MIN(id) FROM DisabledApp GROUP BY package_name)",
            )
            it.execSQL("DROP INDEX IF EXISTS index_DisabledApp_package_name")
            it.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS index_DisabledApp_package_name " +
                    "ON DisabledApp(package_name)",
            )
        }

        // Index for the per-package crash queries added in AppCrashDao
        val MIGRATION_21_22 = Migration(21, 22) {
            it.execSQL(
                "CREATE INDEX IF NOT EXISTS index_AppCrash_package_name_is_deleted " +
                    "ON AppCrash(package_name, is_deleted)",
            )
        }

        @DeleteColumn(tableName = "AppCrash", columnName = "log_dump")
        class AutoMigration12_13 : AutoMigrationSpec
    }

    abstract fun appCrashes(): AppCrashDao
    abstract fun logRecordings(): LogRecordingDao
    abstract fun logNotes(): LogNoteDao

    abstract fun notes(): NoteDao

    abstract fun userFilters(): UserFilterDao
    abstract fun disabledApps(): DisabledAppDao
}
