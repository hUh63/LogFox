package com.f0x1d.logfox.feature.database.impl.data

import com.f0x1d.logfox.feature.database.api.data.NoteDataSource
import com.f0x1d.logfox.feature.database.api.entity.NoteEntity
import com.f0x1d.logfox.feature.database.api.entity.NoteSummaryEntity
import com.f0x1d.logfox.feature.database.impl.data.dao.NoteDao
import com.f0x1d.logfox.feature.database.impl.mapper.toEntity
import com.f0x1d.logfox.feature.database.impl.mapper.toRoomEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class NoteDataSourceImpl @Inject constructor(
    private val noteDao: NoteDao,
) : NoteDataSource {

    override fun getAllAsFlow(): Flow<List<NoteEntity>> =
        noteDao.getAllAsFlow().map { notes -> notes.map { it.toEntity() } }

    override fun searchAsFlow(query: String): Flow<List<NoteEntity>> =
        noteDao.searchAsFlow(query).map { notes -> notes.map { it.toEntity() } }

    override suspend fun getSummaries(
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long?,
        untilMs: Long?,
    ): List<NoteSummaryEntity> = noteDao.getSummaries(limit, offset, previewLength, sinceMs, untilMs)

    override suspend fun searchSummaries(
        query: String,
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long?,
        untilMs: Long?,
    ): List<NoteSummaryEntity> =
        noteDao.searchSummaries(query, limit, offset, previewLength, sinceMs, untilMs)

    override fun getSummariesAsFlow(previewLength: Int): Flow<List<NoteSummaryEntity>> =
        noteDao.getSummariesAsFlow(previewLength)

    override fun searchSummariesAsFlow(
        query: String,
        previewLength: Int,
    ): Flow<List<NoteSummaryEntity>> = noteDao.searchSummariesAsFlow(query, previewLength)

    override suspend fun getById(id: Long): NoteEntity? = noteDao.getById(id)?.toEntity()

    override fun getByIdAsFlow(id: Long): Flow<NoteEntity?> =
        noteDao.getByIdAsFlow(id).map { it?.toEntity() }

    override suspend fun insert(note: NoteEntity): Long = noteDao.insert(note.toRoomEntity())

    override suspend fun update(note: NoteEntity) = noteDao.update(note.toRoomEntity())

    override suspend fun delete(note: NoteEntity) = noteDao.delete(note.toRoomEntity())

    override suspend fun deleteAll() = noteDao.deleteAll()
}
