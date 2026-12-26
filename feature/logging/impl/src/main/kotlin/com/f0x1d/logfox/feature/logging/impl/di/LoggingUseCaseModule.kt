package com.f0x1d.logfox.feature.logging.impl.di

import com.f0x1d.logfox.feature.logging.api.domain.AddLogLineUseCase
import com.f0x1d.logfox.feature.logging.api.domain.BroadcastLogEventUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatSilentTagUseCase
import com.f0x1d.logfox.feature.logging.api.domain.ClearLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.PublishLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.ExportLogsToUriUseCase
import com.f0x1d.logfox.feature.logging.api.domain.FormatLogLineUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetCaseSensitiveFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetCaseSensitiveUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetBufferedLogsCountUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLastLogUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsAppendedTotalUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsPidFilterUseCase
import com.f0x1d.logfox.feature.logging.api.domain.LoadDmesgLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateSearchModeUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSelectedLogLinesFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetShowLogValuesFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetShowLogValuesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.StartLoggingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateCaseSensitiveUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateLogsUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateQueryUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateSelectedLogLinesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.PlayVirtualDisplayRecordingUseCase
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.impl.vdisplay.PlayVirtualDisplayRecordingUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.vdisplay.RecordingVirtualDisplayUseCase
import com.f0x1d.logfox.feature.logging.impl.vdisplay.VirtualDisplayRecorderImpl
import com.f0x1d.logfox.feature.logging.impl.domain.AddLogLineUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.PublishLogsUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.ClearLogsUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.ExportLogsToUriUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.FormatLogLineUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.BroadcastLogEventUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetCaseSensitiveFlowUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLogcatSilentTagUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetCaseSensitiveUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetBufferedLogsCountUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLastLogUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLogsAppendedTotalUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLogsFlowUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLogsPidFilterUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.LoadDmesgLogsUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLogsSnapshotUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetLogcatBufferSizesUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.SetLogcatBufferSizeUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetQueryFlowUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetQueryUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetSearchModeFlowUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetSearchModeUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.UpdateSearchModeUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetSelectedLogLinesFlowUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetShowLogValuesFlowUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.GetShowLogValuesUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.StartLoggingUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.UpdateCaseSensitiveUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.UpdateLogsUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.UpdateQueryUseCaseImpl
import com.f0x1d.logfox.feature.logging.impl.domain.UpdateSelectedLogLinesUseCaseImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal interface LoggingUseCaseModule {

    @Binds
    fun bindGetLogsFlowUseCase(impl: GetLogsFlowUseCaseImpl): GetLogsFlowUseCase

    @Binds
    fun bindBroadcastLogEventUseCase(impl: BroadcastLogEventUseCaseImpl): BroadcastLogEventUseCase

    @Binds
    fun bindGetLogcatSilentTagUseCase(impl: GetLogcatSilentTagUseCaseImpl): GetLogcatSilentTagUseCase

    @Binds
    fun bindGetQueryFlowUseCase(impl: GetQueryFlowUseCaseImpl): GetQueryFlowUseCase

    @Binds
    fun bindGetQueryUseCase(impl: GetQueryUseCaseImpl): GetQueryUseCase

    @Binds
    fun bindUpdateQueryUseCase(impl: UpdateQueryUseCaseImpl): UpdateQueryUseCase

    @Binds
    fun bindGetSelectedLogLinesFlowUseCase(
        impl: GetSelectedLogLinesFlowUseCaseImpl,
    ): GetSelectedLogLinesFlowUseCase

    @Binds
    fun bindUpdateSelectedLogLinesUseCase(
        impl: UpdateSelectedLogLinesUseCaseImpl,
    ): UpdateSelectedLogLinesUseCase

    @Binds
    fun bindUpdateLogsUseCase(impl: UpdateLogsUseCaseImpl): UpdateLogsUseCase

    @Binds
    fun bindStartLoggingUseCase(impl: StartLoggingUseCaseImpl): StartLoggingUseCase

    @Binds
    fun bindGetLogsPidFilterUseCase(impl: GetLogsPidFilterUseCaseImpl): GetLogsPidFilterUseCase

    @Binds
    fun bindFormatLogLineUseCase(impl: FormatLogLineUseCaseImpl): FormatLogLineUseCase

    @Binds
    fun bindGetShowLogValuesUseCase(impl: GetShowLogValuesUseCaseImpl): GetShowLogValuesUseCase

    @Binds
    fun bindGetShowLogValuesFlowUseCase(impl: GetShowLogValuesFlowUseCaseImpl): GetShowLogValuesFlowUseCase

    @Binds
    fun bindAddLogLineUseCase(impl: AddLogLineUseCaseImpl): AddLogLineUseCase

    @Binds
    fun bindClearLogsUseCase(impl: ClearLogsUseCaseImpl): ClearLogsUseCase

    @Binds
    fun bindPublishLogsUseCase(impl: PublishLogsUseCaseImpl): PublishLogsUseCase

    @Binds
    fun bindGetLogsSnapshotUseCase(impl: GetLogsSnapshotUseCaseImpl): GetLogsSnapshotUseCase

    @Binds
    fun bindGetLogsAppendedTotalUseCase(
        impl: GetLogsAppendedTotalUseCaseImpl,
    ): GetLogsAppendedTotalUseCase

    @Binds
    fun bindGetBufferedLogsCountUseCase(impl: GetBufferedLogsCountUseCaseImpl): GetBufferedLogsCountUseCase

    @Binds
    fun bindGetLogcatBufferSizesUseCase(impl: GetLogcatBufferSizesUseCaseImpl): GetLogcatBufferSizesUseCase

    @Binds
    fun bindSetLogcatBufferSizeUseCase(impl: SetLogcatBufferSizeUseCaseImpl): SetLogcatBufferSizeUseCase

    @Binds
    fun bindGetLastLogUseCase(impl: GetLastLogUseCaseImpl): GetLastLogUseCase

    @Binds
    fun bindGetCaseSensitiveFlowUseCase(impl: GetCaseSensitiveFlowUseCaseImpl): GetCaseSensitiveFlowUseCase

    @Binds
    fun bindGetCaseSensitiveUseCase(impl: GetCaseSensitiveUseCaseImpl): GetCaseSensitiveUseCase

    @Binds
    fun bindUpdateCaseSensitiveUseCase(impl: UpdateCaseSensitiveUseCaseImpl): UpdateCaseSensitiveUseCase

    @Binds
    fun bindGetSearchModeFlowUseCase(impl: GetSearchModeFlowUseCaseImpl): GetSearchModeFlowUseCase

    @Binds
    fun bindGetSearchModeUseCase(impl: GetSearchModeUseCaseImpl): GetSearchModeUseCase

    @Binds
    fun bindUpdateSearchModeUseCase(impl: UpdateSearchModeUseCaseImpl): UpdateSearchModeUseCase

    @Binds
    fun bindExportLogsToUriUseCase(impl: ExportLogsToUriUseCaseImpl): ExportLogsToUriUseCase

    @Binds
    fun bindLoadDmesgLogsUseCase(impl: LoadDmesgLogsUseCaseImpl): LoadDmesgLogsUseCase

    // The recording decorator is what callers get: every step is offered to the recorder
    @Binds
    fun bindVirtualDisplayUseCase(
        impl: RecordingVirtualDisplayUseCase,
    ): VirtualDisplayUseCase

    @Binds
    fun bindVirtualDisplayRecorder(
        impl: VirtualDisplayRecorderImpl,
    ): VirtualDisplayRecorder

    @Binds
    fun bindPlayVirtualDisplayRecordingUseCase(
        impl: PlayVirtualDisplayRecordingUseCaseImpl,
    ): PlayVirtualDisplayRecordingUseCase
}
