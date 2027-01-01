package com.f0x1d.logfox.feature.notes.ui.lognotes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.ClearLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.UpdateLogNoteUseCase
import com.f0x1d.logfox.feature.notes.model.LogNote
import com.f0x1d.logfox.feature.notes.model.LogNoteSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
internal class LogNotesViewModel @Inject constructor(
    logNotesFlowUseCase: LogNotesFlowUseCase,
    private val searchLogNotesUseCase: SearchLogNotesUseCase,
    private val getLogNoteOnceUseCase: GetLogNoteOnceUseCase,
    private val deleteLogNoteUseCase: DeleteLogNoteUseCase,
    private val updateLogNoteUseCase: UpdateLogNoteUseCase,
    private val clearLogNotesUseCase: ClearLogNotesUseCase,
) : ViewModel() {

    private val query = MutableStateFlow("")

    /** True when a search is active - the empty state then says "nothing matched" */
    val searching: Boolean get() = query.value.isNotBlank()

    // Both listings read truncated previews from SQLite: the full content/note is only read
    // for the one row the user actually opens or copies. flatMapLatest cancels the previous
    // query as soon as a newer one arrives.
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

    /** Full row for the one note the user tapped (copy / edit). */
    suspend fun getNote(id: Long): LogNote? = getLogNoteOnceUseCase(id)

    fun updateNote(id: Long, text: String) = viewModelScope.launch {
        val trimmed = text.trim()

        if (trimmed.isNotEmpty()) {
            runCatching { updateLogNoteUseCase(id, trimmed) }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "Failed to update log note")
            }
        }
    }

    fun delete(id: Long) = viewModelScope.launch {
        runCatching { deleteLogNoteUseCase(id) }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.w(error, "Failed to delete log note")
        }
    }

    fun clearAll() = viewModelScope.launch {
        runCatching { clearLogNotesUseCase() }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.w(error, "Failed to clear log notes")
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 120L
    }
}
