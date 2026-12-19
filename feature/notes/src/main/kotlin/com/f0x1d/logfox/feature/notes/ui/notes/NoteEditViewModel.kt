package com.f0x1d.logfox.feature.notes.ui.notes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.GetNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.notes.model.Note
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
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

    /**
     * Emitted once the note is written (or when there was nothing to write).
     *
     * The fragment used to pass a navigation lambda into [save], which the ViewModel invoked
     * from viewModelScope: after a rotation that lambda belonged to the destroyed fragment and
     * findNavController() crashed with "Fragment not attached to a NavController".
     */
    private val savedEvents = Channel<Unit>(Channel.BUFFERED)
    val saved: Flow<Unit> = savedEvents.receiveAsFlow()

    fun save(title: String, body: String) = viewModelScope.launch {
        // Never create completely empty notes: they only clutter the list and there is no
        // way to tell them apart afterwards
        if (title.isBlank() && body.isBlank()) {
            savedEvents.send(Unit)
            return@launch
        }

        saveNoteUseCase(
            id = noteId.takeIf { it > 0L },
            title = title.trim(),
            body = body,
        )

        savedEvents.send(Unit)
    }
}
