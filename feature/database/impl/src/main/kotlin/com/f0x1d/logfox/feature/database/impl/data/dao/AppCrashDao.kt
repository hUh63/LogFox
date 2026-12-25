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
     * Windowed search over the crash list: package name or app name contains [query],
     * case-insensitively, at most [limit] rows, newest first.
     *
     * `instr(lower(...))` instead of LIKE, so a query containing `%` or `_` is not a wildcard.
     * The filter and the row cap both run in SQLite: the search panel used to read (and filter)
     * the whole crash table on every keystroke and every database change.
     */
    @Query(
        """
        SELECT id, app_name, package_name, crash_type, date_and_time, '' AS log,
               log_file, log_dump_file, is_deleted, deleted_time
        FROM AppCrash
        WHERE is_deleted = :deleted
          AND (
              :query = ''
              OR instr(lower(package_name), lower(:query)) > 0
              OR instr(lower(IFNULL(app_name, '')), lower(:query)) > 0
          )
        ORDER BY date_and_time DESC, id DESC
        LIMIT :limit
        """,
    )
    fun searchWindowAsFlow(
        query: String,
        limit: Int,
        deleted: Boolean = false,
    ): Flow<List<AppCrashRoomEntity>>

    /**
     * One page of the crash list filtered in SQLite, newest first
     * (`date_and_time DESC, id DESC` - a total order, since `id` is the primary key).
     *
     * Every bound is nullable: `null` means "do not filter on it". Rows are metadata only, the
     * legacy `log` column stays faked as ''.
     */
    @Query(
        """
        SELECT id, app_name, package_name, crash_type, date_and_time, '' AS log,
               log_file, log_dump_file, is_deleted, deleted_time
        FROM AppCrash
        WHERE is_deleted = 0
          AND (:packageQuery IS NULL OR instr(lower(package_name), lower(:packageQuery)) > 0)
          AND (:crashType IS NULL OR crash_type = :crashType)
          AND (:since IS NULL OR date_and_time >= :since)
          AND (:until IS NULL OR date_and_time <= :until)
        ORDER BY date_and_time DESC, id DESC
        LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun getFilteredPageNewest(
        packageQuery: String?,
        crashType: Int?,
        since: Long?,
        until: Long?,
        limit: Int,
        offset: Int,
    ): List<AppCrashRoomEntity>

    /** [getFilteredPageNewest] with the order flipped, for the oldest-first listing. */
    @Query(
        """
        SELECT id, app_name, package_name, crash_type, date_and_time, '' AS log,
               log_file, log_dump_file, is_deleted, deleted_time
        FROM AppCrash
        WHERE is_deleted = 0
          AND (:packageQuery IS NULL OR instr(lower(package_name), lower(:packageQuery)) > 0)
          AND (:crashType IS NULL OR crash_type = :crashType)
          AND (:since IS NULL OR date_and_time >= :since)
          AND (:until IS NULL OR date_and_time <= :until)
        ORDER BY date_and_time ASC, id ASC
        LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun getFilteredPageOldest(
        packageQuery: String?,
        crashType: Int?,
        since: Long?,
        until: Long?,
        limit: Int,
        offset: Int,
    ): List<AppCrashRoomEntity>

    /**
     * How many crashes the filters of [getFilteredPageNewest] match. `COUNT(*)` instead of
     * reading the matching rows, so reporting "3 of 12 matching" never touches the table.
     */
    @Query(
        """
        SELECT COUNT(*)
        FROM AppCrash
        WHERE is_deleted = 0
          AND (:packageQuery IS NULL OR instr(lower(package_name), lower(:packageQuery)) > 0)
          AND (:crashType IS NULL OR crash_type = :crashType)
          AND (:since IS NULL OR date_and_time >= :since)
          AND (:until IS NULL OR date_and_time <= :until)
        """,
    )
    suspend fun countFiltered(
        packageQuery: String?,
        crashType: Int?,
        since: Long?,
        until: Long?,
    ): Int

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
     * Windowed read of one package's crashes: at most [limit] rows, newest first
     * (`date_and_time DESC, id DESC` - `id` is the primary key, so the order is total and
     * consecutive windows neither repeat nor skip a row).
     *
     * [getAllByPackageAsFlow] stays the unbounded per-package read; the per-app screen now
     * asks for a window like the crash list does, so opening an app that crashed a thousand
     * times no longer transfers a thousand metadata rows for the first frame.
     */
    @Query(
        """
        SELECT id, app_name, package_name, crash_type, date_and_time, '' AS log,
               log_file, log_dump_file, is_deleted, deleted_time
        FROM AppCrash
        WHERE is_deleted = :deleted AND package_name = :packageName
        ORDER BY date_and_time DESC, id DESC
        LIMIT :limit
        """,
    )
    fun getByPackageWindowAsFlow(
        packageName: String,
        limit: Int,
        deleted: Boolean = false,
    ): Flow<List<AppCrashRoomEntity>>

    /**
     * One row per package: the most recent crash by occurrence time (`date_and_time DESC, id DESC`)
     * plus the count of non-deleted (or deleted) crashes for that package.
     *
     * `MAX(id)` picked the latest INSERT, not the latest crash: Dropbox imports and history
     * backfill insert old crashes with larger auto-increment ids, which made an ancient crash
     * represent the package and sorted stale groups to the top.
     */
    @Query(
        """
        SELECT c.id, c.app_name, c.package_name, c.crash_type, c.date_and_time, '' AS log,
               c.log_file, c.log_dump_file, c.is_deleted, c.deleted_time, t.crash_count AS crash_count
        FROM AppCrash c
        JOIN (
            SELECT package_name, COUNT(*) AS crash_count
            FROM AppCrash
            WHERE is_deleted = :deleted
            GROUP BY package_name
        ) t ON t.package_name = c.package_name
        WHERE c.is_deleted = :deleted
          AND c.id = (
              SELECT c2.id
              FROM AppCrash c2
              WHERE c2.package_name = c.package_name AND c2.is_deleted = :deleted
              ORDER BY c2.date_and_time DESC, c2.id DESC
              LIMIT 1
          )
        ORDER BY c.date_and_time DESC, c.id DESC
        """,
    )
    fun getGroupsAsFlow(deleted: Boolean = false): Flow<List<AppCrashGroupRow>>

    /**
     * Windowed read of the per-package groups: the same aggregation as [getGroupsAsFlow], capped
     * to [limit] packages and ordered by the newest crash of each
     * (`date_and_time DESC, id DESC` - `id` is the primary key, so the order is total and
     * consecutive windows neither repeat nor skip a package).
     */
    @Query(
        """
        SELECT c.id, c.app_name, c.package_name, c.crash_type, c.date_and_time, '' AS log,
               c.log_file, c.log_dump_file, c.is_deleted, c.deleted_time, t.crash_count AS crash_count
        FROM AppCrash c
        JOIN (
            SELECT package_name, COUNT(*) AS crash_count
            FROM AppCrash
            WHERE is_deleted = :deleted
            GROUP BY package_name
        ) t ON t.package_name = c.package_name
        WHERE c.is_deleted = :deleted
          AND c.id = (
              SELECT c2.id
              FROM AppCrash c2
              WHERE c2.package_name = c.package_name AND c2.is_deleted = :deleted
              ORDER BY c2.date_and_time DESC, c2.id DESC
              LIMIT 1
          )
        ORDER BY c.date_and_time DESC, c.id DESC
        LIMIT :limit
        """,
    )
    fun getGroupsWindowAsFlow(limit: Int, deleted: Boolean = false): Flow<List<AppCrashGroupRow>>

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
