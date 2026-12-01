package com.f0x1d.logfox.feature.notes.ui.lognotes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.ClearLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.UpdateLogNoteUseCase
import com.f0x1d.logfox.feature.notes.model.LogNote
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class LogNotesViewModel @Inject constructor(
    logNotesFlowUseCase: LogNotesFlowUseCase,
    private val deleteLogNoteUseCase: DeleteLogNoteUseCase,
    private val updateLogNoteUseCase: UpdateLogNoteUseCase,
    private val clearLogNotesUseCase: ClearLogNotesUseCase,
) : ViewModel() {

    private val query = MutableStateFlow("")

    /** True when a search is active - the empty state then says "nothing matched" */
    val searching: Boolean get() = query.value.isNotBlank()

    val notes = combine(logNotesFlowUseCase(), query) { notes, text ->
        if (text.isBlank()) {
            notes
        } else {
            // Matching the log body matters as much as the note itself: users remember
            // "the crash I annotated", not the exact words they wrote
            notes.filter { note ->
                note.note.contains(text, ignoreCase = true) ||
                    note.content.contains(text, ignoreCase = true) ||
                    note.tag.contains(text, ignoreCase = true)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setQuery(text: String) {
        query.value = text
    }

    fun updateNote(note: LogNote, text: String) = viewModelScope.launch {
        val trimmed = text.trim()

        if (trimmed.isNotEmpty()) {
            updateLogNoteUseCase(note.copy(note = trimmed))
        }
    }

    fun delete(note: LogNote) = viewModelScope.launch {
        deleteLogNoteUseCase(note)
    }

    fun clearAll() = viewModelScope.launch {
        clearLogNotesUseCase()
    }
}
