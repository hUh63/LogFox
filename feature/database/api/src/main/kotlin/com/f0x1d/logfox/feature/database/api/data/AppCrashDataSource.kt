package com.f0x1d.logfox.feature.database.api.data

import com.f0x1d.logfox.feature.database.api.entity.AppCrashEntity
import com.f0x1d.logfox.feature.database.api.entity.AppCrashFilterEntity
import com.f0x1d.logfox.feature.database.api.entity.AppCrashGroupEntity
import com.f0x1d.logfox.feature.database.api.entity.AppCrashPageEntity
import kotlinx.coroutines.flow.Flow

interface AppCrashDataSource {

    fun getAllAsFlow(deleted: Boolean = false): Flow<List<AppCrashEntity>>

    /**
     * Live window of the crashes whose package name or app name contains [query]
     * (case-insensitive), at most [limit] rows, newest first. Filter and cap run in SQLite.
     *
     * An empty [query] matches every crash, so this doubles as the bounded read of the whole
     * list without a separate unfiltered window query.
     */
    fun searchWindowAsFlow(query: String, limit: Int, deleted: Boolean = false): Flow<List<AppCrashEntity>>

    fun getAllByPackageAsFlow(packageName: String, deleted: Boolean = false): Flow<List<AppCrashEntity>>

    /**
     * Live window of one package's crashes: at most [limit] rows, newest first, filtered and
     * capped in SQLite.
     */
    fun getByPackageWindowAsFlow(
        packageName: String,
        limit: Int,
        deleted: Boolean = false,
    ): Flow<List<AppCrashEntity>>

    /** One row per package: its newest crash plus that package's total count, aggregated in SQL. */
    fun getGroupsAsFlow(deleted: Boolean = false): Flow<List<AppCrashGroupEntity>>

    /**
     * Live window of the per-package groups: at most [limit] packages, newest crash first,
     * aggregated and capped in SQL.
     */
    fun getGroupsWindowAsFlow(limit: Int, deleted: Boolean = false): Flow<List<AppCrashGroupEntity>>

    /**
     * One page of the crash list matching [filter], ordered newest first (or oldest first when
     * [oldestFirst]). At most [limit] rows are read; `hasMore` tells whether the filters matched
     * rows past this page.
     */
    suspend fun getFilteredPage(
        filter: AppCrashFilterEntity,
        limit: Int,
        offset: Int,
        oldestFirst: Boolean = false,
    ): AppCrashPageEntity

    /** How many crashes [filter] matches (all pages, the ordering plays no part). */
    suspend fun countFiltered(filter: AppCrashFilterEntity): Int

    suspend fun getAll(deleted: Boolean = false): List<AppCrashEntity>

    fun getByIdAsFlow(id: Long): Flow<AppCrashEntity?>

    suspend fun getById(id: Long): AppCrashEntity?

    suspend fun getAllByPackageName(packageName: String): List<AppCrashEntity>

    suspend fun getAllByDateAndTime(dateAndTime: Long, packageName: String): List<AppCrashEntity>

    suspend fun existsByDateAndTime(dateAndTime: Long, packageName: String): Boolean

    suspend fun insert(appCrash: AppCrashEntity): Long

    suspend fun update(appCrash: AppCrashEntity)

    suspend fun delete(appCrash: AppCrashEntity)

    suspend fun markDeleted(id: Long, time: Long = System.currentTimeMillis())

    suspend fun deleteByPackageName(packageName: String, time: Long = System.currentTimeMillis())

    suspend fun deleteAll(time: Long = System.currentTimeMillis())

    suspend fun clearIfNeeded()
}
