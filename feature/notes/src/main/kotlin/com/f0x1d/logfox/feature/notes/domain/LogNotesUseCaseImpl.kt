package com.f0x1d.logfox.feature.notes.domain

import com.f0x1d.logfox.feature.database.api.data.LogNoteDataSource
import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.notes.data.toModel
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.notes.model.LogNoteSummary
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class LogNotesFlowUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : LogNotesFlowUseCase {
    override fun invoke(): Flow<List<LogNote>> =
        dataSource.getAllAsFlow().map { notes -> notes.map { it.toModel() } }
}

internal class SearchLogNotesUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : SearchLogNotesUseCase {
    override fun invoke(query: String): Flow<List<LogNote>> =
        dataSource.searchAsFlow(query).map { notes -> notes.map { it.toModel() } }
}

internal class AddLogNoteUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : AddLogNoteUseCase {
    override suspend fun invoke(source: LogNoteSource, note: String): Long = dataSource.insert(
        LogNoteEntity(
            logId = source.logId,
            dateAndTime = source.dateAndTime,
            level = source.level.name,
            tag = source.tag,
            content = source.content,
            note = note,
            createdAt = System.currentTimeMillis(),
        ),
    )
}

internal class UpdateLogNoteUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : UpdateLogNoteUseCase {
    override suspend fun invoke(note: LogNote) = dataSource.update(
        LogNoteEntity(
            id = note.id,
            logId = note.logId,
            dateAndTime = note.dateAndTime,
            level = note.level.name,
            tag = note.tag,
            content = note.content,
            note = note.note,
            createdAt = note.createdAt,
        ),
    )
}

internal class DeleteLogNoteUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : DeleteLogNoteUseCase {
    override suspend fun invoke(note: LogNote) = dataSource.delete(
        LogNoteEntity(
            id = note.id,
            logId = note.logId,
            dateAndTime = note.dateAndTime,
            level = note.level.name,
            tag = note.tag,
            content = note.content,
            note = note.note,
            createdAt = note.createdAt,
        ),
    )
}

internal class ClearLogNotesUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : ClearLogNotesUseCase {
    override suspend fun invoke() = dataSource.deleteAll()
}

internal class GetLogNoteSummariesUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : GetLogNoteSummariesUseCase {
    override suspend fun invoke(limit: Int, offset: Int, previewLength: Int): List<LogNoteSummary> =
        dataSource.getSummaries(limit, offset, previewLength).map { summary ->
            LogNoteSummary(
                id = summary.id,
                logId = summary.logId,
                dateAndTime = summary.dateAndTime,
                level = runCatching { LogLevel.valueOf(summary.level) }.getOrDefault(LogLevel.INFO),
                tag = summary.tag,
                contentPreview = summary.contentPreview,
                contentLength = summary.contentLength,
                notePreview = summary.notePreview,
                noteLength = summary.noteLength,
                createdAt = summary.createdAt,
            )
        }
}

internal class GetLogNoteOnceUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : GetLogNoteOnceUseCase {
    override suspend fun invoke(id: Long): LogNote? = dataSource.getById(id)?.toModel()
}
