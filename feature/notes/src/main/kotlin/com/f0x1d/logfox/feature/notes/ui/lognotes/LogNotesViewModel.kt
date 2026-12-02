package com.f0x1d.logfox.feature.notes.ui.lognotes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.ClearLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.UpdateLogNoteUseCase
import com.f0x1d.logfox.feature.notes.model.LogNote
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
internal class LogNotesViewModel @Inject constructor(
    logNotesFlowUseCase: LogNotesFlowUseCase,
    private val searchLogNotesUseCase: SearchLogNotesUseCase,
    private val deleteLogNoteUseCase: DeleteLogNoteUseCase,
    private val updateLogNoteUseCase: UpdateLogNoteUseCase,
    private val clearLogNotesUseCase: ClearLogNotesUseCase,
) : ViewModel() {

    private val query = MutableStateFlow("")

    /** True when a search is active - the empty state then says "nothing matched" */
    val searching: Boolean get() = query.value.isNotBlank()

    // The search itself runs inside SQLite: filtering in memory meant reading the whole
    // table on every keystroke, which gets slow once there are thousands of notes.
    // flatMapLatest cancels the previous query as soon as a newer one arrives.
    val notes = query
        .debounce { text -> if (text.isBlank()) 0L else SEARCH_DEBOUNCE_MS }
        .flatMapLatest { text ->
            if (text.isBlank()) {
                logNotesFlowUseCase()
            } else {
                searchLogNotesUseCase(text)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setQuery(text: String) {
        query.value = text
    }

    fun updateNote(note: LogNote, text: String) = viewModelScope.launch {
        val trimmed = text.trim()

        if (trimmed.isNotEmpty()) {
            updateLogNoteUseCase(note.copy(note = trimmed))
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 120L
    }

    fun delete(note: LogNote) = viewModelScope.launch {
        deleteLogNoteUseCase(note)
    }

    fun clearAll() = viewModelScope.launch {
        clearLogNotesUseCase()
    }
}
