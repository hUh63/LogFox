package com.f0x1d.logfox.feature.dataviewer.impl.di

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.ExportDatabaseUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.FetchRemoteFileUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetDatabasePageUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetDatabaseTablesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetLocalDatabasesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetLocalSharedPreferencesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetPreferencesEntriesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.ListRemoteFilesUseCase
import com.f0x1d.logfox.feature.dataviewer.impl.data.DataViewerRepositoryImpl
import com.f0x1d.logfox.feature.dataviewer.impl.data.DatabaseDataSource
import com.f0x1d.logfox.feature.dataviewer.impl.data.DatabaseDataSourceImpl
import com.f0x1d.logfox.feature.dataviewer.impl.data.PreferencesDataSource
import com.f0x1d.logfox.feature.dataviewer.impl.data.PreferencesDataSourceImpl
import com.f0x1d.logfox.feature.dataviewer.impl.data.RemoteFilesDataSource
import com.f0x1d.logfox.feature.dataviewer.impl.data.RemoteFilesDataSourceImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.ExportDatabaseUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.FetchRemoteFileUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.GetDatabasePageUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.GetDatabaseTablesUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.GetLocalDatabasesUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.GetLocalSharedPreferencesUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.GetPreferencesEntriesUseCaseImpl
import com.f0x1d.logfox.feature.dataviewer.impl.domain.ListRemoteFilesUseCaseImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal interface DataViewerModule {

    // One instance for the whole process: the copy of a database that has already been taken is
    // cached inside the data source, and an unscoped binding created a new one (with an empty
    // cache, i.e. one more full copy) for every injection
    @Binds
    @Singleton
    fun bindDatabaseDataSource(impl: DatabaseDataSourceImpl): DatabaseDataSource

    @Binds
    fun bindPreferencesDataSource(impl: PreferencesDataSourceImpl): PreferencesDataSource

    @Binds
    fun bindRemoteFilesDataSource(impl: RemoteFilesDataSourceImpl): RemoteFilesDataSource

    @Binds
    fun bindDataViewerRepository(impl: DataViewerRepositoryImpl): DataViewerRepository

    @Binds
    fun bindGetLocalDatabasesUseCase(impl: GetLocalDatabasesUseCaseImpl): GetLocalDatabasesUseCase

    @Binds
    fun bindGetLocalSharedPreferencesUseCase(
        impl: GetLocalSharedPreferencesUseCaseImpl,
    ): GetLocalSharedPreferencesUseCase

    @Binds
    fun bindListRemoteFilesUseCase(impl: ListRemoteFilesUseCaseImpl): ListRemoteFilesUseCase

    @Binds
    fun bindFetchRemoteFileUseCase(impl: FetchRemoteFileUseCaseImpl): FetchRemoteFileUseCase

    @Binds
    fun bindGetDatabaseTablesUseCase(impl: GetDatabaseTablesUseCaseImpl): GetDatabaseTablesUseCase

    @Binds
    fun bindGetDatabasePageUseCase(impl: GetDatabasePageUseCaseImpl): GetDatabasePageUseCase

    @Binds
    fun bindGetPreferencesEntriesUseCase(impl: GetPreferencesEntriesUseCaseImpl): GetPreferencesEntriesUseCase

    @Binds
    fun bindExportDatabaseUseCase(impl: ExportDatabaseUseCaseImpl): ExportDatabaseUseCase
}
