package com.f0x1d.logfox.di

import com.f0x1d.logfox.core.utils.GsonSkip
import com.google.gson.ExclusionStrategy
import com.google.gson.FieldAttributes
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object GsonModule {

    @Provides
    @Singleton
    fun provideGson(): Gson = GsonBuilder()
        // LogFox never serialises JSON into HTML; Gson's default html-safe escaping turned
        // every '<', '>', '&', '=' and '\'' into a 6-byte \uXXXX escape, inflating log payloads
        // (read_logs / search_logs are mostly `key=value` and `<init>` text) up to 6x on the wire.
        .disableHtmlEscaping()
        .addSerializationExclusionStrategy(
            object : ExclusionStrategy {
                override fun shouldSkipField(f: FieldAttributes) = f.getAnnotation(GsonSkip::class.java) != null
                override fun shouldSkipClass(clazz: Class<*>?) = false
            },
        )
        .create()
}
