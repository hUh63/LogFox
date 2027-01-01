package com.f0x1d.logfox.feature.database.impl.data

import com.f0x1d.logfox.feature.database.api.data.LogNoteDataSource
import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.database.api.entity.LogNoteSummaryEntity
import com.f0x1d.logfox.feature.database.impl.data.dao.LogNoteDao
import com.f0x1d.logfox.feature.database.impl.mapper.toEntity
import com.f0x1d.logfox.feature.database.impl.mapper.toRoomEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class LogNoteDataSourceImpl @Inject constructor(
    private val logNoteDao: LogNoteDao,
) : LogNoteDataSource {

    override fun getSummariesAsFlow(previewLength: Int): Flow<List<LogNoteSummaryEntity>> =
        logNoteDao.getSummariesAsFlow(previewLength)

    override fun searchSummariesAsFlow(
        query: String,
        previewLength: Int,
    ): Flow<List<LogNoteSummaryEntity>> = logNoteDao.searchSummariesAsFlow(query, previewLength)

    override suspend fun getSummaries(
        limit: Int,
        offset: Int,
        previewLength: Int,
    ): List<LogNoteSummaryEntity> = logNoteDao.getSummaries(limit, offset, previewLength)

    override suspend fun getById(id: Long): LogNoteEntity? = logNoteDao.getById(id)?.toEntity()

    override suspend fun insert(note: LogNoteEntity): Long = logNoteDao.insert(note.toRoomEntity())

    override suspend fun update(note: LogNoteEntity) = logNoteDao.update(note.toRoomEntity())

    override suspend fun updateNoteText(id: Long, note: String) = logNoteDao.updateNoteText(id, note)

    override suspend fun delete(note: LogNoteEntity) = logNoteDao.delete(note.toRoomEntity())

    override suspend fun deleteById(id: Long) = logNoteDao.deleteById(id)

    override suspend fun deleteAll() = logNoteDao.deleteAll()
}
