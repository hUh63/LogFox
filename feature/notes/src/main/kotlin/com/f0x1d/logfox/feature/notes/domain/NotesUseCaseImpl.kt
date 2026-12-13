package com.f0x1d.logfox.feature.notes.domain

import com.f0x1d.logfox.feature.database.api.data.NoteDataSource
import com.f0x1d.logfox.feature.database.api.entity.NoteEntity
import com.f0x1d.logfox.feature.notes.data.toModel
import com.f0x1d.logfox.feature.notes.model.Note
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class NotesFlowUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : NotesFlowUseCase {
    override fun invoke(): Flow<List<Note>> =
        dataSource.getAllAsFlow().map { notes -> notes.map { it.toModel() } }
}

internal class SearchNotesUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : SearchNotesUseCase {
    override fun invoke(query: String): Flow<List<Note>> =
        dataSource.searchAsFlow(query).map { notes -> notes.map { it.toModel() } }
}

internal class GetNoteSummariesFlowUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : GetNoteSummariesFlowUseCase {
    override fun invoke(previewLength: Int): Flow<List<NoteSummary>> =
        dataSource.getSummariesAsFlow(previewLength).map { summaries -> summaries.toModels() }
}

internal class SearchNoteSummariesFlowUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : SearchNoteSummariesFlowUseCase {
    override fun invoke(query: String, previewLength: Int): Flow<List<NoteSummary>> =
        dataSource.searchSummariesAsFlow(query, previewLength).map { summaries -> summaries.toModels() }
}

private fun List<com.f0x1d.logfox.feature.database.api.entity.NoteSummaryEntity>.toModels() =
    map { summary ->
        NoteSummary(
            id = summary.id,
            title = summary.title,
            preview = summary.preview,
            bodyLength = summary.bodyLength,
            createdAt = summary.createdAt,
            updatedAt = summary.updatedAt,
        )
    }

internal class GetNoteUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : GetNoteUseCase {
    // A single row instead of "read every note (body included) and pick one in memory"
    override fun invoke(id: Long): Flow<Note?> =
        dataSource.getByIdAsFlow(id).map { note -> note?.toModel() }
}

internal class SaveNoteUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : SaveNoteUseCase {
    override suspend fun invoke(id: Long?, title: String, body: String): Long {
        val now = System.currentTimeMillis()
        val existing = id?.let { dataSource.getById(it) }

        return if (existing == null) {
            // A stale editor (the note was deleted elsewhere) must not lose its text; reusing
            // the id keeps every reference to it valid instead of forking a second note
            dataSource.insert(
                NoteEntity(
                    id = id ?: 0,
                    title = title,
                    body = body,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        } else {
            dataSource.update(existing.copy(title = title, body = body, updatedAt = now))
            existing.id
        }
    }
}

internal class GetNoteOnceUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : GetNoteOnceUseCase {
    override suspend fun invoke(id: Long): Note? = dataSource.getById(id)?.toModel()
}

internal class DeleteNoteByIdUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : DeleteNoteByIdUseCase {
    override suspend fun invoke(id: Long) {
        val existing = dataSource.getById(id) ?: return

        dataSource.delete(existing)
    }
}

internal class DeleteNoteUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : DeleteNoteUseCase {
    override suspend fun invoke(note: Note) = dataSource.delete(
        NoteEntity(
            id = note.id,
            title = note.title,
            body = note.body,
            createdAt = note.createdAt,
            updatedAt = note.updatedAt,
        ),
    )
}

internal class GetNoteSummariesUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : GetNoteSummariesUseCase {
    override suspend fun invoke(limit: Int, offset: Int, previewLength: Int): List<NoteSummary> =
        dataSource.getSummaries(limit, offset, previewLength).map { summary ->
            NoteSummary(
                id = summary.id,
                title = summary.title,
                preview = summary.preview,
                bodyLength = summary.bodyLength,
                createdAt = summary.createdAt,
                updatedAt = summary.updatedAt,
            )
        }
}

internal class SearchNoteSummariesUseCaseImpl @Inject constructor(
    private val dataSource: NoteDataSource,
) : SearchNoteSummariesUseCase {
    override suspend fun invoke(
        query: String,
        limit: Int,
        offset: Int,
        previewLength: Int,
    ): List<NoteSummary> = dataSource.searchSummaries(query, limit, offset, previewLength)
        .map { summary ->
            NoteSummary(
                id = summary.id,
                title = summary.title,
                preview = summary.preview,
                bodyLength = summary.bodyLength,
                createdAt = summary.createdAt,
                updatedAt = summary.updatedAt,
            )
        }
}
