package com.f0x1d.logfox.feature.notes.domain

import com.f0x1d.logfox.feature.database.api.data.LogNoteDataSource
import com.f0x1d.logfox.feature.database.api.entity.LogNoteEntity
import com.f0x1d.logfox.feature.database.api.entity.LogNoteSummaryEntity
import com.f0x1d.logfox.feature.notes.data.toModel
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.notes.model.LogNoteSummary
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Preview length for listing queries; full content/note is only read on tap by id. */
private const val LIST_PREVIEW_LENGTH = 512

internal class LogNotesFlowUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : LogNotesFlowUseCase {
    override fun invoke(): Flow<List<LogNoteSummary>> =
        dataSource.getSummariesAsFlow(LIST_PREVIEW_LENGTH).map { notes -> notes.map { it.toModel() } }
}

internal class SearchLogNotesUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : SearchLogNotesUseCase {
    override fun invoke(query: String): Flow<List<LogNoteSummary>> =
        dataSource.searchSummariesAsFlow(query, LIST_PREVIEW_LENGTH)
            .map { notes -> notes.map { it.toModel() } }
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
    override suspend fun invoke(id: Long, note: String) = dataSource.updateNoteText(id, note)
}

internal class DeleteLogNoteUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : DeleteLogNoteUseCase {
    override suspend fun invoke(id: Long) = dataSource.deleteById(id)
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
        dataSource.getSummaries(limit, offset, previewLength).map { it.toModel() }
}

internal fun LogNoteSummaryEntity.toModel(): LogNoteSummary = LogNoteSummary(
    id = id,
    logId = logId,
    dateAndTime = dateAndTime,
    level = runCatching { LogLevel.valueOf(level) }.getOrDefault(LogLevel.INFO),
    tag = tag,
    contentPreview = contentPreview,
    contentLength = contentLength,
    notePreview = notePreview,
    noteLength = noteLength,
    createdAt = createdAt,
)

internal class GetLogNoteOnceUseCaseImpl @Inject constructor(
    private val dataSource: LogNoteDataSource,
) : GetLogNoteOnceUseCase {
    override suspend fun invoke(id: Long): LogNote? = dataSource.getById(id)?.toModel()
}
