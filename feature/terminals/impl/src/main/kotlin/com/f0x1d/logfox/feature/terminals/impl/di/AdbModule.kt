package com.f0x1d.logfox.feature.terminals.impl.di

import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import com.f0x1d.logfox.feature.terminals.impl.AdbConnectionManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Publishes the wireless ADB connection as [AdbConnectionController].
 *
 * The setup screen lives in the `app` module and cannot see the internal implementation, so the
 * contract is bound here instead of being injected as the concrete class.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class AdbModule {

    @Binds
    @Singleton
    abstract fun bindAdbConnectionController(impl: AdbConnectionManager): AdbConnectionController
}
