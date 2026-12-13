package com.f0x1d.logfox.feature.database.impl.data.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.f0x1d.logfox.feature.database.impl.entity.AppCrashRoomEntity
import kotlinx.coroutines.flow.Flow

@Dao
internal interface AppCrashDao {

    private companion object {
        private const val DAYS_30 = 30L * 24 * 3600 * 1000
    }

    // The list only needs metadata. Selecting `log` (the legacy full crash dump, up to
    // hundreds of KB per row) for every crash and on every change made the first frame of
    // the list heavy enough to stall on long histories; the column is faked as '' and the
    // details screen still reads it with SELECT * by id. No LIMIT on purpose: the same flow
    // feeds the per-app crash counters
    @Query(
        """
        SELECT id, app_name, package_name, crash_type, date_and_time, '' AS log,
               log_file, log_dump_file, is_deleted, deleted_time
        FROM AppCrash
        WHERE is_deleted = :deleted
        ORDER BY date_and_time DESC
        """,
    )
    fun getAllAsFlow(deleted: Boolean = false): Flow<List<AppCrashRoomEntity>>

    /**
     * Same projection as [getAllAsFlow], narrowed to one package.
     *
     * The per-app screen used to collect the whole table and filter it in memory, so opening
     * one app still read every crash ever collected (metadata for all of them).
     */
    @Query(
        """
        SELECT id, app_name, package_name, crash_type, date_and_time, '' AS log,
               log_file, log_dump_file, is_deleted, deleted_time
        FROM AppCrash
        WHERE is_deleted = :deleted AND package_name = :packageName
        ORDER BY date_and_time DESC
        """,
    )
    fun getAllByPackageAsFlow(
        packageName: String,
        deleted: Boolean = false,
    ): Flow<List<AppCrashRoomEntity>>

    /**
     * One row per package: the newest crash (`MAX(id)` is the newest insert) plus the count.
     *
     * The homepage used to read every crash metadata row and group it in memory, so a long
     * history was fully transferred and grouped on every write just to show one row per app.
     */
    @Query(
        """
        SELECT c.id, c.app_name, c.package_name, c.crash_type, c.date_and_time, '' AS log,
               c.log_file, c.log_dump_file, c.is_deleted, c.deleted_time, t.crash_count AS crash_count
        FROM AppCrash c
        JOIN (
            SELECT package_name, MAX(id) AS last_id, COUNT(*) AS crash_count
            FROM AppCrash
            WHERE is_deleted = :deleted
            GROUP BY package_name
        ) t ON t.last_id = c.id
        ORDER BY c.date_and_time DESC
        """,
    )
    fun getGroupsAsFlow(deleted: Boolean = false): Flow<List<AppCrashGroupRow>>

    @Query("SELECT * FROM AppCrash WHERE is_deleted = :deleted ORDER BY date_and_time DESC")
    suspend fun getAll(deleted: Boolean = false): List<AppCrashRoomEntity>

    @Query("SELECT * FROM AppCrash WHERE id = :id")
    fun getByIdAsFlow(id: Long): Flow<AppCrashRoomEntity?>

    @Query("SELECT * FROM AppCrash WHERE id = :id")
    suspend fun getById(id: Long): AppCrashRoomEntity?

    @Query("SELECT * FROM AppCrash WHERE package_name = :packageName AND is_deleted = 0")
    suspend fun getAllByPackageName(packageName: String): List<AppCrashRoomEntity>

    // This includes deleted ones as it will help to skip them
    @Query(
        "SELECT * FROM AppCrash WHERE date_and_time = :dateAndTime AND package_name = :packageName",
    )
    suspend fun getAllByDateAndTime(dateAndTime: Long, packageName: String): List<AppCrashRoomEntity>

    // Only "is there one" is needed when a crash is collected: SELECT * hydrated the legacy
    // `log` column (hundreds of KB per row) just to run isNullOrEmpty() on the result
    @Query(
        "SELECT EXISTS(SELECT 1 FROM AppCrash WHERE date_and_time = :dateAndTime AND package_name = :packageName)",
    )
    suspend fun existsByDateAndTime(dateAndTime: Long, packageName: String): Boolean

    @Insert
    suspend fun insert(appCrash: AppCrashRoomEntity): Long

    @Update
    suspend fun update(appCrash: AppCrashRoomEntity)

    @Update
    suspend fun update(appCrashes: List<AppCrashRoomEntity>)

    suspend fun delete(appCrash: AppCrashRoomEntity) {
        update(appCrash.copy(isDeleted = true, deletedTime = System.currentTimeMillis()))
    }

    @Query(
        "UPDATE AppCrash SET is_deleted = 1, deleted_time = :time WHERE package_name = :packageName",
    )
    suspend fun deleteByPackageName(packageName: String, time: Long = System.currentTimeMillis())

    @Query("UPDATE AppCrash SET is_deleted = 1, deleted_time = :time")
    suspend fun deleteAll(time: Long = System.currentTimeMillis())

    // Targeted update: writing the whole row back blanked the legacy `log` column because
    // the domain model does not carry it
    @Query("UPDATE AppCrash SET is_deleted = 1, deleted_time = :time WHERE id = :id")
    suspend fun markDeleted(id: Long, time: Long = System.currentTimeMillis())

    @Query(
        "DELETE FROM AppCrash WHERE is_deleted = 1 AND deleted_time IS NOT NULL AND deleted_time <= :threshold",
    )
    suspend fun deleteExpiredDeleted(threshold: Long): Int

    @Transaction
    suspend fun clearIfNeeded() {
        // One DELETE instead of hydrating every soft-deleted row (a SELECT * that included the
        // legacy `log` column) and issuing one DELETE per row - this runs after every crash
        deleteExpiredDeleted(System.currentTimeMillis() - DAYS_30)
    }

    @Delete
    suspend fun _delete(crashes: List<AppCrashRoomEntity>)
}

/** Projection of [AppCrashDao.getGroupsAsFlow]: the newest crash of a package and its count. */
internal data class AppCrashGroupRow(
    @Embedded val crash: AppCrashRoomEntity,
    @ColumnInfo(name = "crash_count") val crashCount: Int,
)
