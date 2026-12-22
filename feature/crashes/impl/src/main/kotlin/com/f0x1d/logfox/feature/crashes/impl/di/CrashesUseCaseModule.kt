package com.f0x1d.logfox.feature.crashes.impl.di

import com.f0x1d.logfox.feature.crashes.api.domain.BackfillCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ClearAllCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ClearMappingUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ImportMappingUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.IsMappingAvailableUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.DeleteAllCrashesByPackageNameUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.DeleteCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashReportUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashToFileUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashToZipUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesGroupsFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashAndLogByIdFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashByIdFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashesSearchQueryFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetProcessExitReasonsUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ImportDropboxCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.FlushPendingCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ProcessLogLineCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.UpdateCrashesSearchQueryUseCase
import com.f0x1d.logfox.feature.crashes.impl.domain.BackfillCrashesUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ClearAllCrashesUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ClearMappingUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ImportMappingUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.IsMappingAvailableUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.DeleteAllCrashesByPackageNameUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.DeleteCrashUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ExportCrashReportUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ExportCrashToFileUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ExportCrashToZipUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.GetAllCrashesFlowUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.GetAllCrashesGroupsFlowUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.GetCrashAndLogByIdFlowUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.GetCrashByIdFlowUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.GetCrashesSearchQueryFlowUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.GetProcessExitReasonsUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ImportDropboxCrashUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.FlushPendingCrashesUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.ProcessLogLineCrashesUseCaseImpl
import com.f0x1d.logfox.feature.crashes.impl.domain.UpdateCrashesSearchQueryUseCaseImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal interface CrashesUseCaseModule {

    @Binds
    fun bindGetAllCrashesFlowUseCase(impl: GetAllCrashesFlowUseCaseImpl): GetAllCrashesFlowUseCase

    @Binds
    fun bindGetAllCrashesGroupsFlowUseCase(
        impl: GetAllCrashesGroupsFlowUseCaseImpl,
    ): GetAllCrashesGroupsFlowUseCase

    @Binds
    fun bindGetCrashByIdFlowUseCase(impl: GetCrashByIdFlowUseCaseImpl): GetCrashByIdFlowUseCase

    @Binds
    fun bindGetCrashAndLogByIdFlowUseCase(impl: GetCrashAndLogByIdFlowUseCaseImpl): GetCrashAndLogByIdFlowUseCase

    @Binds
    fun bindDeleteCrashUseCase(impl: DeleteCrashUseCaseImpl): DeleteCrashUseCase

    @Binds
    fun bindDeleteAllCrashesByPackageNameUseCase(
        impl: DeleteAllCrashesByPackageNameUseCaseImpl,
    ): DeleteAllCrashesByPackageNameUseCase

    @Binds
    fun bindClearAllCrashesUseCase(impl: ClearAllCrashesUseCaseImpl): ClearAllCrashesUseCase

    @Binds
    fun bindUpdateCrashesSearchQueryUseCase(
        impl: UpdateCrashesSearchQueryUseCaseImpl,
    ): UpdateCrashesSearchQueryUseCase

    @Binds
    fun bindGetCrashesSearchQueryFlowUseCase(
        impl: GetCrashesSearchQueryFlowUseCaseImpl,
    ): GetCrashesSearchQueryFlowUseCase

    @Binds
    fun bindProcessLogLineCrashesUseCase(
        impl: ProcessLogLineCrashesUseCaseImpl,
    ): ProcessLogLineCrashesUseCase

    @Binds
    fun bindFlushPendingCrashesUseCase(
        impl: FlushPendingCrashesUseCaseImpl,
    ): FlushPendingCrashesUseCase

    @Binds
    fun bindBackfillCrashesUseCase(
        impl: BackfillCrashesUseCaseImpl,
    ): BackfillCrashesUseCase

    @Binds
    fun bindExportCrashToFileUseCase(
        impl: ExportCrashToFileUseCaseImpl,
    ): ExportCrashToFileUseCase

    @Binds
    fun bindExportCrashReportUseCase(
        impl: ExportCrashReportUseCaseImpl,
    ): ExportCrashReportUseCase

    @Binds
    fun bindIsMappingAvailableUseCase(impl: IsMappingAvailableUseCaseImpl): IsMappingAvailableUseCase

    @Binds
    fun bindImportMappingUseCase(impl: ImportMappingUseCaseImpl): ImportMappingUseCase

    @Binds
    fun bindClearMappingUseCase(impl: ClearMappingUseCaseImpl): ClearMappingUseCase

    @Binds
    fun bindExportCrashToZipUseCase(
        impl: ExportCrashToZipUseCaseImpl,
    ): ExportCrashToZipUseCase

    @Binds
    fun bindGetProcessExitReasonsUseCase(
        impl: GetProcessExitReasonsUseCaseImpl,
    ): GetProcessExitReasonsUseCase

    @Binds
    fun bindImportDropboxCrashUseCase(
        impl: ImportDropboxCrashUseCaseImpl,
    ): ImportDropboxCrashUseCase
}
