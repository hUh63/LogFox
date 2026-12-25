package com.f0x1d.logfox.feature.datetime.impl

import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal interface DateTimeFormatterModule {

    @Binds
    @Singleton
    fun bindDateTimeFormatter(dateTimeFormatterImpl: DateTimeFormatterImpl): DateTimeFormatter
}
