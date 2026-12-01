package com.f0x1d.logfox.feature.notes.ui.notes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.NotesFlowUseCase
import com.f0x1d.logfox.feature.notes.model.Note
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class NotesViewModel @Inject constructor(
    notesFlowUseCase: NotesFlowUseCase,
    private val deleteNoteUseCase: DeleteNoteUseCase,
) : ViewModel() {

    val notes = notesFlowUseCase()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun delete(note: Note) = viewModelScope.launch {
        deleteNoteUseCase(note)
    }
}
