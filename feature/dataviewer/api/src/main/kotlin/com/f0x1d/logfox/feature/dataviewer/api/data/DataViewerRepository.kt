package com.f0x1d.logfox.feature.dataviewer.api.data

import android.net.Uri
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile
import java.io.File

/**
 * Reads SQLite databases and SharedPreferences files: the ones of this app directly, the ones of
 * another app through the currently selected terminal (root or Shizuku).
 *
 * Every failable operation throws, the use cases wrap it into a [Result].
 */
interface DataViewerRepository {

    /** Database files of this app, companion files (`-wal`, `-shm`, `-journal`) are filtered out. */
    fun localDatabases(): List<DatabaseFile>

    /** SharedPreferences files of this app. */
    fun localSharedPreferences(): List<SharedPreferencesFile>

    /** Lists `/data/data/<package>/databases` and `/data/data/<package>/shared_prefs`. */
    suspend fun listRemoteFiles(packageName: String): RemoteFiles

    /**
     * Pulls a file of another app into our cache directory and returns the local copy.
     *
     * A file larger than 32 MB is rejected.
     */
    suspend fun fetchRemoteFile(packageName: String, remotePath: String): File

    suspend fun tables(databasePath: String): List<String>

    /** Reads one page of [table], [offset] and [limit] are row based. */
    suspend fun tablePage(databasePath: String, table: String, offset: Int, limit: Int): DatabaseTablePage

    suspend fun preferenceEntries(preferencesPath: String): List<PreferenceEntry>

    /** Writes a consistent copy of [databasePath] (including its WAL) into [uri]. */
    suspend fun exportDatabase(databasePath: String, uri: Uri)
}
