package com.f0x1d.logfox.di

import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.vdisplay.VirtualDisplayLogRecorderImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class VirtualDisplayLogRecorderModule {

    @Binds
    @Singleton
    abstract fun bindVirtualDisplayLogRecorder(
        impl: VirtualDisplayLogRecorderImpl,
    ): VirtualDisplayLogRecorder
}
