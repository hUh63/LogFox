package com.f0x1d.logfox.di

import com.f0x1d.logfox.crashselfcheck.DropboxCrashImporter
import com.f0x1d.logfox.feature.crashes.api.domain.SyncDropboxCrashesUseCase
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Binds the dropbox importer to the crashes API.
 *
 * The implementation has to live in the app module: reading the system dropbox needs a terminal
 * (Root / Shizuku / ADB), and `feature/crashes` may not depend on `feature/terminals`. This is
 * the same shape as [VirtualDisplayLogRecorderModule].
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DropboxCrashModule {

    @Binds
    @Singleton
    abstract fun bindSyncDropboxCrashesUseCase(
        impl: DropboxCrashImporter,
    ): SyncDropboxCrashesUseCase
}
