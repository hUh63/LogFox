package com.f0x1d.logfox.feature.notes.di

import com.f0x1d.logfox.feature.notes.domain.AddLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.AddLogNoteUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.ClearLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.ClearLogNotesUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.DeleteLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteLogNoteUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCase
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteByIdUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.DeleteNoteUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteOnceUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.GetLogNoteSummariesUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.GetNoteOnceUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteOnceUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesFlowUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteSummariesUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.GetNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.GetNoteUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.LogNotesFlowUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.NotesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.NotesFlowUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.SaveNoteUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.SearchLogNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchLogNotesUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesFlowUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesFlowUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNoteSummariesUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.SearchNotesUseCase
import com.f0x1d.logfox.feature.notes.domain.SearchNotesUseCaseImpl
import com.f0x1d.logfox.feature.notes.domain.UpdateLogNoteUseCase
import com.f0x1d.logfox.feature.notes.domain.UpdateLogNoteUseCaseImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal interface NotesModule {

    @Binds
    fun bindLogNotesFlowUseCase(impl: LogNotesFlowUseCaseImpl): LogNotesFlowUseCase

    @Binds
    fun bindGetLogNoteSummariesUseCase(
        impl: GetLogNoteSummariesUseCaseImpl,
    ): GetLogNoteSummariesUseCase

    @Binds
    fun bindGetLogNoteOnceUseCase(impl: GetLogNoteOnceUseCaseImpl): GetLogNoteOnceUseCase

    @Binds
    fun bindGetNoteSummariesUseCase(impl: GetNoteSummariesUseCaseImpl): GetNoteSummariesUseCase

    @Binds
    fun bindGetNoteSummariesFlowUseCase(
        impl: GetNoteSummariesFlowUseCaseImpl,
    ): GetNoteSummariesFlowUseCase

    @Binds
    fun bindSearchNoteSummariesFlowUseCase(
        impl: SearchNoteSummariesFlowUseCaseImpl,
    ): SearchNoteSummariesFlowUseCase

    @Binds
    fun bindSearchNoteSummariesUseCase(
        impl: SearchNoteSummariesUseCaseImpl,
    ): SearchNoteSummariesUseCase

    @Binds
    fun bindSearchLogNotesUseCase(impl: SearchLogNotesUseCaseImpl): SearchLogNotesUseCase

    @Binds
    fun bindAddLogNoteUseCase(impl: AddLogNoteUseCaseImpl): AddLogNoteUseCase

    @Binds
    fun bindUpdateLogNoteUseCase(impl: UpdateLogNoteUseCaseImpl): UpdateLogNoteUseCase

    @Binds
    fun bindDeleteLogNoteUseCase(impl: DeleteLogNoteUseCaseImpl): DeleteLogNoteUseCase

    @Binds
    fun bindClearLogNotesUseCase(impl: ClearLogNotesUseCaseImpl): ClearLogNotesUseCase

    @Binds
    fun bindNotesFlowUseCase(impl: NotesFlowUseCaseImpl): NotesFlowUseCase

    @Binds
    fun bindSearchNotesUseCase(impl: SearchNotesUseCaseImpl): SearchNotesUseCase

    @Binds
    fun bindGetNoteUseCase(impl: GetNoteUseCaseImpl): GetNoteUseCase

    @Binds
    fun bindSaveNoteUseCase(impl: SaveNoteUseCaseImpl): SaveNoteUseCase

    @Binds
    fun bindDeleteNoteUseCase(impl: DeleteNoteUseCaseImpl): DeleteNoteUseCase

    @Binds
    fun bindGetNoteOnceUseCase(impl: GetNoteOnceUseCaseImpl): GetNoteOnceUseCase

    @Binds
    fun bindDeleteNoteByIdUseCase(impl: DeleteNoteByIdUseCaseImpl): DeleteNoteByIdUseCase
}
