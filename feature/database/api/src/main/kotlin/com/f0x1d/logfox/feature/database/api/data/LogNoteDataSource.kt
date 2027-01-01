package com.f0x1d.logfox.feature.database.api.data

import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.database.api.entity.LogNoteSummaryEntity
import kotlinx.coroutines.flow.Flow

interface LogNoteDataSource {

    /** Listing queries: both long fields are cut to a preview inside SQLite. */
    fun getSummariesAsFlow(previewLength: Int): Flow<List<LogNoteSummaryEntity>>

    fun searchSummariesAsFlow(query: String, previewLength: Int): Flow<List<LogNoteSummaryEntity>>

    /** One page of log notes with both long fields cut to a preview inside SQLite. */
    suspend fun getSummaries(limit: Int, offset: Int, previewLength: Int): List<LogNoteSummaryEntity>

    suspend fun getById(id: Long): LogNoteEntity?

    suspend fun insert(note: LogNoteEntity): Long

    suspend fun update(note: LogNoteEntity)

    /** Targeted note-text update: avoids rewriting a long `content` column on every edit. */
    suspend fun updateNoteText(id: Long, note: String)

    suspend fun delete(note: LogNoteEntity)

    suspend fun deleteById(id: Long)

    suspend fun deleteAll()
}
