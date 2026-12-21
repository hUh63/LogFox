package com.f0x1d.logfox.feature.dataviewer.presentation

import android.net.Uri
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFileKind
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile

internal sealed interface DataViewerCommand {

    data class PackageNameChanged(val value: String) : DataViewerCommand

    data class ItemClicked(val id: String) : DataViewerCommand

    data object LoadRemoteClicked : DataViewerCommand

    data object BackClicked : DataViewerCommand

    data object PreviousPageClicked : DataViewerCommand

    data object NextPageClicked : DataViewerCommand

    data object ExportClicked : DataViewerCommand

    /** The document the user picked for the export, the picker itself is started by the screen. */
    data class ExportUriSelected(val uri: Uri) : DataViewerCommand

    data class LocalDatabasesLoaded(val databases: List<DatabaseFile>) : DataViewerCommand

    data class LocalSharedPreferencesLoaded(val files: List<SharedPreferencesFile>) : DataViewerCommand

    data class RemoteFilesLoaded(val files: RemoteFiles) : DataViewerCommand

    data class RemoteFileFetched(val path: String, val kind: RemoteFileKind) : DataViewerCommand

    data class TablesLoaded(val databasePath: String, val tables: List<String>) : DataViewerCommand

    data class PageLoaded(
        val databasePath: String,
        val table: String,
        val pageIndex: Int,
        val page: DatabaseTablePage,
    ) : DataViewerCommand

    data class EntriesLoaded(val path: String, val entries: List<PreferenceEntry>) : DataViewerCommand

    data object Exported : DataViewerCommand

    data class Failed(val message: String?) : DataViewerCommand
}
