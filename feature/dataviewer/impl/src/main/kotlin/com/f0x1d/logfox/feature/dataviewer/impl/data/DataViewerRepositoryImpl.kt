package com.f0x1d.logfox.feature.dataviewer.impl.data

import android.content.Context
import android.net.Uri
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject

internal class DataViewerRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val databaseDataSource: DatabaseDataSource,
    private val preferencesDataSource: PreferencesDataSource,
    private val remoteFilesDataSource: RemoteFilesDataSource,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : DataViewerRepository {

    override fun localDatabases(): List<DatabaseFile> = databaseDataSource.localDatabases()

    override fun localSharedPreferences(): List<SharedPreferencesFile> = preferencesDataSource.localSharedPreferences()

    override suspend fun listRemoteFiles(packageName: String): RemoteFiles = remoteFilesDataSource.listFiles(packageName)

    override suspend fun fetchRemoteFile(packageName: String, remotePath: String): File = remoteFilesDataSource.fetchFile(packageName, remotePath)

    override suspend fun tables(databasePath: String): List<String> = databaseDataSource.tables(databasePath)

    override suspend fun tablePage(databasePath: String, table: String, offset: Int, limit: Int): DatabaseTablePage = databaseDataSource.page(databasePath, table, offset, limit)

    override suspend fun preferenceEntries(preferencesPath: String): List<PreferenceEntry> = preferencesDataSource.entries(preferencesPath)

    override suspend fun exportDatabase(databasePath: String, uri: Uri) {
        withContext(ioDispatcher) {
            // The export goes through the same cache copy the viewer reads: a database of this
            // app is in WAL mode, the rows that still live in the -wal file would be missing
            // otherwise
            databaseDataSource.withCopyForRead(databasePath) { source ->
                val output = context.contentResolver.openOutputStream(uri)
                    ?: throw FileNotFoundException("cannot open $uri")

                output.use { stream ->
                    source.inputStream().use { input -> input.copyTo(stream) }
                }
            }
        }
    }
}
