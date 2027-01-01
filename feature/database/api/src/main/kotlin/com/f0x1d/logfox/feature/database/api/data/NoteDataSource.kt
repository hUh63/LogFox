package com.f0x1d.logfox.feature.database.api.data

import com.f0x1d.logfox.feature.database.api.entity.NoteEntity
import com.f0x1d.logfox.feature.database.api.entity.NoteSummaryEntity
import kotlinx.coroutines.flow.Flow

interface NoteDataSource {

    fun getAllAsFlow(): Flow<List<NoteEntity>>

    fun searchAsFlow(query: String): Flow<List<NoteEntity>>

    /**
     * One page of notes with the body cut to [previewLength] characters *inside SQLite*.
     *
     * Listing used to read every note (bodies included) and slice the result in memory.
     */
    suspend fun getSummaries(
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<NoteSummaryEntity>

    /** Live list of summaries, body truncated by SQLite. */
    fun getSummariesAsFlow(previewLength: Int): Flow<List<NoteSummaryEntity>>

    /** Live search over title/body, body truncated by SQLite. */
    fun searchSummariesAsFlow(query: String, previewLength: Int): Flow<List<NoteSummaryEntity>>

    /** One page of search hits, body truncated by SQLite. */
    suspend fun searchSummaries(
        query: String,
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<NoteSummaryEntity>

    suspend fun getById(id: Long): NoteEntity?

    fun getByIdAsFlow(id: Long): Flow<NoteEntity?>

    suspend fun insert(note: NoteEntity): Long

    suspend fun update(note: NoteEntity)

    suspend fun delete(note: NoteEntity)

    suspend fun deleteAll()
}
