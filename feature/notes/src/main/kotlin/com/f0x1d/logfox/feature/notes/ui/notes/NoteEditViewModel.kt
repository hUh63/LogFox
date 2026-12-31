package com.f0x1d.logfox.feature.notes.ui.notes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.GetNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.notes.model.Note
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import timber.log.Timber

/**
 * What the editor has to do once a save attempt finished.
 *
 * [SavedAsNewNote] is the stale-editor case: the row the editor was opened for is gone and the
 * text was stored as a new note instead. [SaveFailed] keeps the editor open with whatever the
 * user typed - the write used to run unguarded in `viewModelScope`, so a failing insert threw
 * the exception into the scope (an uncaught exception in the main dispatcher: nothing shown to
 * the user, nothing navigated).
 */
internal sealed interface NoteEditEvent {

    /** Written (or there was nothing to write): the editor closes. */
    data object Saved : NoteEditEvent

    /** Written as a new note because the original row was gone. */
    data object SavedAsNewNote : NoteEditEvent

    /** Nothing was written: the text stays in the editor. */
    data class SaveFailed(val messageRes: Int) : NoteEditEvent
}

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
     * Emitted once per save attempt.
     *
     * The fragment used to pass a navigation lambda into [save], which the ViewModel invoked
     * from viewModelScope: after a rotation that lambda belonged to the destroyed fragment and
     * findNavController() crashed with "Fragment not attached to a NavController".
     */
    private val events = Channel<NoteEditEvent>(Channel.BUFFERED)
    val noteEvents: Flow<NoteEditEvent> = events.receiveAsFlow()

    /**
     * A save is already running: a second tap on "Save" used to start a second insert (two
     * identical notes for a new note) and to send a second `Saved` event, whose second
     * popBackStack() closed the list screen as well.
     */
    private var saving = false

    fun save(title: String, body: String) {
        if (saving) return

        saving = true

        viewModelScope.launch {
            try {
                saveInternal(title, body)
            } finally {
                saving = false
            }
        }
    }

    private suspend fun saveInternal(title: String, body: String) {
        // Never create completely empty notes: they only clutter the list and there is no
        // way to tell them apart afterwards
        if (title.isBlank() && body.isBlank()) {
            events.send(NoteEditEvent.Saved)
            return
        }

        val requestedId = noteId.takeIf { it > 0L }

        try {
            val savedId = saveNoteUseCase(
                id = requestedId,
                title = title.trim(),
                body = body,
            )

            // The use case answers with the id it really used: a different one means the row the
            // editor was opened for was gone and the text went into a new note
            events.send(
                if (requestedId != null && savedId != requestedId) {
                    NoteEditEvent.SavedAsNewNote
                } else {
                    NoteEditEvent.Saved
                },
            )
        } catch (cancellation: CancellationException) {
            // The screen went away (or the view model was cleared): not a failed save
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "failed to save the note")

            events.send(NoteEditEvent.SaveFailed(Strings.note_save_failed))
        }
    }
}
