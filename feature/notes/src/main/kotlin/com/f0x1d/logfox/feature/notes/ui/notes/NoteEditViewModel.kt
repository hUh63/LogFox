package com.f0x1d.logfox.feature.notes.ui.notes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.GetNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.notes.model.Note
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class NoteEditViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    getNoteUseCase: GetNoteUseCase,
    private val saveNoteUseCase: SaveNoteUseCase,
) : ViewModel() {

    private val noteId: Long = savedStateHandle.get<Long>("noteId") ?: -1L

    /** null for a new note; the editor pre-fills its fields from this */
    val existing: Flow<Note?> = if (noteId > 0L) getNoteUseCase(noteId) else flowOf(null)

    val isNew: Boolean get() = noteId <= 0L

    fun save(title: String, body: String, onSaved: () -> Unit) = viewModelScope.launch {
        // Never create completely empty notes: they only clutter the list and there is no
        // way to tell them apart afterwards
        if (title.isBlank() && body.isBlank()) {
            onSaved()
            return@launch
        }

        saveNoteUseCase(
            id = noteId.takeIf { it > 0L },
            title = title.trim(),
            body = body,
        )

        onSaved()
    }
}
