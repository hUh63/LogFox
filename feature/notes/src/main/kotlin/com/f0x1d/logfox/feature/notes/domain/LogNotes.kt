package com.f0x1d.logfox.feature.notes.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.notes.model.LogNoteSummary
import kotlinx.coroutines.flow.Flow

interface LogNotesFlowUseCase {
    operator fun invoke(): Flow<List<LogNoteSummary>>
}

/**
 * Everything a note keeps about the line it points at.
 *
 * Taken from the rendered list item instead of the live buffer: by the time the user confirms
 * the dialog the line may already have been evicted from the buffer.
 */
data class LogNoteSource(
    val logId: Long,
    val dateAndTime: Long,
    val level: LogLevel,
    val tag: String,
    val content: String,
)

/** Full-text search over note text, log body and tag (executed by SQLite, not in memory). */
interface SearchLogNotesUseCase {
    operator fun invoke(query: String): Flow<List<LogNoteSummary>>
}

interface AddLogNoteUseCase {
    suspend operator fun invoke(source: LogNoteSource, note: String): Long
}

interface UpdateLogNoteUseCase {
    suspend operator fun invoke(id: Long, note: String)
}

interface DeleteLogNoteUseCase {
    suspend operator fun invoke(id: Long)
}

interface ClearLogNotesUseCase {
    suspend operator fun invoke()
}

/**
 * One page of log notes, with both long fields already truncated by SQLite.
 *
 * The content of a log note is a whole log line, so reading them full-length for a listing (and
 * then throwing most of it away) was the expensive part of this call.
 */
interface GetLogNoteSummariesUseCase {
    suspend operator fun invoke(limit: Int, offset: Int, previewLength: Int): List<LogNoteSummary>
}

/**
 * One log note with its full content and note text.
 *
 * The listings return previews (the content of a log note is a whole log line), so this is how a
 * caller reads the full text of the one it picked.
 */
interface GetLogNoteOnceUseCase {
    suspend operator fun invoke(id: Long): LogNote?
}
