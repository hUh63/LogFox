package com.f0x1d.logfox.feature.notes.ui.lognotes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.f0x1d.logfox.feature.notes.domain.ClearLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCase
import com.f0x1d.logfox.feature.notes.model.LogNote
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class LogNotesViewModel @Inject constructor(
    logNotesFlowUseCase: LogNotesFlowUseCase,
    private val deleteLogNoteUseCase: DeleteLogNoteUseCase,
    private val clearLogNotesUseCase: ClearLogNotesUseCase,
) : ViewModel() {

    val notes = logNotesFlowUseCase()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun delete(note: LogNote) = viewModelScope.launch {
        deleteLogNoteUseCase(note)
    }

    fun clearAll() = viewModelScope.launch {
        clearLogNotesUseCase()
    }
}
