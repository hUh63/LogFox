package com.f0x1d.logfox.feature.notes.domain

import com.f0x1d.logfox.feature.notes.model.Note
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import kotlinx.coroutines.flow.Flow

interface NotesFlowUseCase {
    operator fun invoke(): Flow<List<Note>>
}

/** Full-text search over note title and body (executed by SQLite). */
interface SearchNotesUseCase {
    operator fun invoke(query: String): Flow<List<Note>>
}

interface GetNoteUseCase {
    operator fun invoke(id: Long): Flow<Note?>
}

/**
 * Creates (id == null) or updates a note and returns its id.
 * Updating an unknown id silently creates a new note so a stale editor can never lose text.
 */
interface SaveNoteUseCase {
    suspend operator fun invoke(id: Long?, title: String, body: String): Long
}

interface DeleteNoteUseCase {
    suspend operator fun invoke(note: Note)
}

/**
 * Live page of note summaries (body truncated by SQLite), for the notes list.
 *
 * The list used to collect every note with its whole body and render a page of it: a note
 * holding a pasted log dump made the first frame - and every keystroke in the search field -
 * copy megabytes into the heap.
 */
interface GetNoteSummariesFlowUseCase {
    operator fun invoke(previewLength: Int = 200): Flow<List<NoteSummary>>
}

/** Live search returning summaries: the body is truncated by SQLite. */
interface SearchNoteSummariesFlowUseCase {
    operator fun invoke(query: String, previewLength: Int = 200): Flow<List<NoteSummary>>
}

/**
 * One page of notes, with the body already truncated by SQLite.
 *
 * Listing used to read the whole table (bodies included) and then drop all but a page in memory.
 */
interface GetNoteSummariesUseCase {
    suspend operator fun invoke(
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<NoteSummary>
}

/** One page of notes matching [query] (title or body), body truncated by SQLite. */
interface SearchNoteSummariesUseCase {
    suspend operator fun invoke(
        query: String,
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<NoteSummary>
}

/** One-shot read for callers that are not collecting the list (e.g. the MCP server). */
interface GetNoteOnceUseCase {
    suspend operator fun invoke(id: Long): Note?
}

interface DeleteNoteByIdUseCase {
    suspend operator fun invoke(id: Long)
}
