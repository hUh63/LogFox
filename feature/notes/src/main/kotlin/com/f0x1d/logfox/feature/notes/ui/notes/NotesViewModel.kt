package com.f0x1d.logfox.feature.notes.ui.notes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.model.NoteSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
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

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
internal class NotesViewModel @Inject constructor(
    private val getNoteSummariesFlowUseCase: GetNoteSummariesFlowUseCase,
    private val searchNoteSummariesUseCase: SearchNoteSummariesUseCase,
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
                getNoteSummariesFlowUseCase(limit = LIST_LIMIT, previewLength = PREVIEW_LENGTH)
            } else {
                flow {
                    emit(
                        searchNoteSummariesUseCase(
                            query = text,
                            limit = LIST_LIMIT,
                            offset = 0,
                            previewLength = PREVIEW_LENGTH,
                        ),
                    )
                }
            }
        }

    val notes = combine(searchedNotes, sort) { notes, order ->
        when (order) {
            NotesSort.UPDATED -> notes.sortedByDescending { it.updatedAt }
            NotesSort.CREATED -> notes.sortedByDescending { it.createdAt }
            NotesSort.TITLE -> notes.sortedBy { it.title.lowercase() }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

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

        /** One page is plenty for a list; the count above it is still the page size. */
        const val LIST_LIMIT = 500

        /** Characters of the body shown per row. */
        const val PREVIEW_LENGTH = 200
    }

    fun delete(noteId: Long) = viewModelScope.launch {
        deleteNoteByIdUseCase(noteId)
    }
}
