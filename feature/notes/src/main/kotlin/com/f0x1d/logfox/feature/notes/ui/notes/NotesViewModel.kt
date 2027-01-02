package com.f0x1d.logfox.feature.notes.ui.notes

import java.util.Locale
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesFlowUseCase
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import com.f0x1d.logfox.feature.notes.ui.formatRelativeTime
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

internal enum class NotesSort { UPDATED, CREATED, TITLE }

/**
 * One row of the list: the note and its already formatted time.
 *
 * The adapter used to call `DateUtils.getRelativeTimeSpanString` from `onBindViewHolder`, once
 * per bind and per attachment of the row, while reading `System.currentTimeMillis()` right there
 * - expensive, and the readable time stayed frozen at the moment the row had been bound. The
 * time is now computed here, from a reference time that only changes once a minute.
 */
internal data class NoteRow(val note: NoteSummary, val timeText: String)

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
internal class NotesViewModel @Inject constructor(
    private val getNoteSummariesFlowUseCase: GetNoteSummariesFlowUseCase,
    private val searchNoteSummariesFlowUseCase: SearchNoteSummariesFlowUseCase,
    private val deleteNoteByIdUseCase: DeleteNoteByIdUseCase,
) : ViewModel() {

    private val query = MutableStateFlow("")
    private val sort = MutableStateFlow(NotesSort.UPDATED)

    val currentSort: NotesSort get() = sort.value

    val searching: Boolean get() = query.value.isNotBlank()

    // Both paths read summaries: the body is truncated by SQLite, so a note holding a pasted
    // log dump is never copied into the heap for a list row. Search runs in SQLite too
    // (flatMapLatest cancels stale queries); only the sort order is applied in memory, since it
    // is a cheap comparison on the already-filtered page
    private val searchedNotes = query
        .debounce { text -> if (text.isBlank()) 0L else SEARCH_DEBOUNCE_MS }
        .flatMapLatest { text ->
            if (text.isBlank()) {
                getNoteSummariesFlowUseCase(previewLength = PREVIEW_LENGTH)
            } else {
                searchNoteSummariesFlowUseCase(query = text, previewLength = PREVIEW_LENGTH)
            }
        }

    val notes = combine(searchedNotes, sort, minuteTicker()) { notes, order, now ->
        val sorted = when (order) {
            NotesSort.UPDATED -> notes.sortedByDescending { it.updatedAt }
            NotesSort.CREATED -> notes.sortedByDescending { it.createdAt }
            NotesSort.TITLE -> notes.sortedBy { it.title.lowercase(Locale.ROOT) }
        }

        sorted.map { note -> NoteRow(note, formatRelativeTime(note.updatedAt, now)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The reference time for the relative timestamps: wakes up at every minute boundary, which
     * is the granularity [formatRelativeTime] formats with.
     */
    private fun minuteTicker(): Flow<Long> = flow {
        while (true) {
            val now = System.currentTimeMillis()

            emit(now)

            delay(MINUTE_MS - now % MINUTE_MS)
        }
    }

    fun setQuery(text: String) {
        query.value = text
    }

    fun cycleSort() {
        sort.value = when (sort.value) {
            NotesSort.UPDATED -> NotesSort.CREATED
            NotesSort.CREATED -> NotesSort.TITLE
            NotesSort.TITLE -> NotesSort.UPDATED
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 120L

        /** Characters of the body shown per row. */
        const val PREVIEW_LENGTH = 200

        /** Granularity of the relative timestamps in the list. */
        const val MINUTE_MS = 60_000L
    }

    fun delete(noteId: Long) = viewModelScope.launch {
        deleteNoteByIdUseCase(noteId)
    }
}
