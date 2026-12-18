package com.f0x1d.logfox.feature.logging.impl.di

import com.f0x1d.logfox.feature.logging.api.data.DmesgRepository
import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.data.LogLineParser
import com.f0x1d.logfox.feature.logging.api.data.LoggingRepository
import com.f0x1d.logfox.feature.logging.api.domain.SurvivalLogSink
import com.f0x1d.logfox.feature.logging.impl.data.DmesgRepositoryImpl
import com.f0x1d.logfox.feature.logging.impl.data.LogLineFormatterRepositoryImpl
import com.f0x1d.logfox.feature.logging.impl.data.LogLineParserImpl
import com.f0x1d.logfox.feature.logging.impl.data.LoggingRepositoryImpl
import com.f0x1d.logfox.feature.logging.impl.data.SurvivalLogSinkImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal interface RepositoriesModule {

    @Binds
    fun bindLogLineFormatterRepository(
        impl: LogLineFormatterRepositoryImpl,
    ): LogLineFormatterRepository

    @Binds
    fun bindLoggingRepository(impl: LoggingRepositoryImpl): LoggingRepository

    @Binds
    @Singleton
    fun bindLogLineParser(impl: LogLineParserImpl): LogLineParser

    @Binds
    fun bindDmesgRepository(impl: DmesgRepositoryImpl): DmesgRepository

    @Binds
    @Singleton
    fun bindSurvivalLogSink(impl: SurvivalLogSinkImpl): SurvivalLogSink
}
