package com.f0x1d.logfox.feature.crashes.api.data

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesGroupsWindow
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQuery
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQueryResult
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesWindow
import kotlinx.coroutines.flow.Flow

interface CrashesRepository {
    fun getAllAsFlow(): Flow<List<AppCrash>>

    /** Crashes of one package only, so the per-app screen never reads the whole table. */
    fun getAllByPackageAsFlow(packageName: String): Flow<List<AppCrash>>

    /**
     * Live window of one package's crashes: at most [limit] rows, newest first, plus whether
     * the package has crashes past the window. Filtered and capped in SQLite.
     */
    fun getByPackageWindowAsFlow(packageName: String, limit: Int): Flow<AppCrashesWindow>

    /**
     * One entry per package: its newest crash and the number of crashes it has.
     *
     * Aggregated in SQL, so the crashes list no longer reads and groups the whole table.
     */
    fun getGroupsAsFlow(): Flow<List<AppCrashesCount>>

    /**
     * Live window of the per-package groups: at most [limit] packages, newest crash first,
     * plus whether more packages exist past the window. Aggregated and capped in SQLite.
     */
    fun getGroupsWindowAsFlow(limit: Int): Flow<AppCrashesGroupsWindow>

    /**
     * Live window of the crashes whose package name or app name contains [query], at most
     * [limit] rows, plus whether more rows exist past the window.
     */
    fun searchWindowAsFlow(query: String, limit: Int): Flow<AppCrashesWindow>

    /**
     * One filtered page of the stored crashes plus the matched and stored totals.
     * Filtration, ordering, the row cap and both counts all run in SQLite.
     */
    suspend fun query(query: AppCrashesQuery): AppCrashesQueryResult

    fun getByIdAsFlow(id: Long): Flow<AppCrash?>

    suspend fun getAll(): List<AppCrash>

    suspend fun getById(id: Long): AppCrash?

    suspend fun getAllByDateAndTime(dateAndTime: Long, packageName: String): List<AppCrash>

    /** Cheap "is this crash already stored" check that never loads the crash body. */
    suspend fun existsByDateAndTime(dateAndTime: Long, packageName: String): Boolean

    suspend fun insert(appCrash: AppCrash): Long

    suspend fun update(item: AppCrash)

    suspend fun delete(item: AppCrash)

    suspend fun deleteAllByPackageName(packageName: String)

    /**
     * Physically removes crashes that have been soft-deleted for 30 days.
     */
    suspend fun clearDeletedIfNeeded()

    suspend fun clear()
}
