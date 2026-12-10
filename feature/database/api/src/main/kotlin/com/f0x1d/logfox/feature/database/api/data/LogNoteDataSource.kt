package com.f0x1d.logfox.feature.database.api.data

import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.database.api.entity.LogNoteSummaryEntity
import kotlinx.coroutines.flow.Flow

interface LogNoteDataSource {

    fun getAllAsFlow(): Flow<List<LogNoteEntity>>

    fun searchAsFlow(query: String): Flow<List<LogNoteEntity>>

    suspend fun getAll(): List<LogNoteEntity>

    /** One page of log notes with both long fields cut to a preview inside SQLite. */
    suspend fun getSummaries(limit: Int, offset: Int, previewLength: Int): List<LogNoteSummaryEntity>

    suspend fun getById(id: Long): LogNoteEntity?

    suspend fun insert(note: LogNoteEntity): Long

    suspend fun update(note: LogNoteEntity)

    suspend fun delete(note: LogNoteEntity)

    suspend fun deleteAll()
}
