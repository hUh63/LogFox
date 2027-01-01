package com.f0x1d.logfox.feature.database.impl.di

import android.content.Context
import androidx.room.Room
import com.f0x1d.logfox.feature.database.impl.AppDatabase
import com.f0x1d.logfox.feature.database.impl.data.dao.AppCrashDao
import com.f0x1d.logfox.feature.database.impl.data.dao.DisabledAppDao
import com.f0x1d.logfox.feature.database.impl.data.dao.LogNoteDao
import com.f0x1d.logfox.feature.database.impl.data.dao.NoteDao
import com.f0x1d.logfox.feature.database.impl.data.dao.LogRecordingDao
import com.f0x1d.logfox.feature.database.impl.data.dao.UserFilterDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object RoomModule {

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext ctx: Context): AppDatabase = Room
        .databaseBuilder(ctx, AppDatabase::class.java, "main_database")
        // No migration chain any more: a database written by an older build is recreated from
        // the current schema (the old one was an accumulation of 21 patches)
        .fallbackToDestructiveMigration(dropAllTables = true)
        .build()

    @Provides
    fun provideAppCrashDao(database: AppDatabase): AppCrashDao = database.appCrashes()

    @Provides
    fun provideLogRecordingDao(database: AppDatabase): LogRecordingDao = database.logRecordings()

    @Provides
    fun provideUserFilterDao(database: AppDatabase): UserFilterDao = database.userFilters()

    @Provides
    fun provideDisabledAppDao(database: AppDatabase): DisabledAppDao = database.disabledApps()

    @Provides
    fun provideLogNoteDao(database: AppDatabase): LogNoteDao = database.logNotes()

    @Provides
    fun provideNoteDao(database: AppDatabase): NoteDao = database.notes()
}
