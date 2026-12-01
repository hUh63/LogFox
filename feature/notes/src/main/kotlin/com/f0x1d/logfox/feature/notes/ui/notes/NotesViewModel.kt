package com.f0x1d.logfox.feature.notes.ui.notes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.NotesFlowUseCase
import com.f0x1d.logfox.feature.notes.model.Note
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

internal enum class NotesSort { UPDATED, CREATED, TITLE }

@HiltViewModel
internal class NotesViewModel @Inject constructor(
    notesFlowUseCase: NotesFlowUseCase,
    private val deleteNoteUseCase: DeleteNoteUseCase,
) : ViewModel() {

    private val query = MutableStateFlow("")
    private val sort = MutableStateFlow(NotesSort.UPDATED)

    val currentSort: NotesSort get() = sort.value

    val searching: Boolean get() = query.value.isNotBlank()

    val notes = combine(notesFlowUseCase(), query, sort) { notes, text, order ->
        val filtered = if (text.isBlank()) {
            notes
        } else {
            notes.filter { note ->
                note.title.contains(text, ignoreCase = true) ||
                    note.body.contains(text, ignoreCase = true)
            }
        }

        when (order) {
            NotesSort.UPDATED -> filtered.sortedByDescending { it.updatedAt }
            NotesSort.CREATED -> filtered.sortedByDescending { it.createdAt }
            NotesSort.TITLE -> filtered.sortedBy { it.title.lowercase() }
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

    fun delete(note: Note) = viewModelScope.launch {
        deleteNoteUseCase(note)
    }
}
