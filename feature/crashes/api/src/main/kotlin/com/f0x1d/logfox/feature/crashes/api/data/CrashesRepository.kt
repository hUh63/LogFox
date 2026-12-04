package com.f0x1d.logfox.feature.crashes.api.data

import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import kotlinx.coroutines.flow.Flow

interface CrashesRepository {
    fun getAllAsFlow(): Flow<List<AppCrash>>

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
