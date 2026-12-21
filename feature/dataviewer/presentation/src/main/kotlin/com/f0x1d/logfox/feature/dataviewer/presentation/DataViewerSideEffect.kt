package com.f0x1d.logfox.feature.dataviewer.presentation

import android.net.Uri
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFileKind

internal sealed interface DataViewerSideEffect {

    // Handled by the effect handler

    data object LoadLocalDatabases : DataViewerSideEffect

    data object LoadLocalSharedPreferences : DataViewerSideEffect

    data class LoadRemoteFiles(val packageName: String) : DataViewerSideEffect

    data class LoadTables(val databasePath: String) : DataViewerSideEffect

    data class LoadPage(val databasePath: String, val table: String, val pageIndex: Int) : DataViewerSideEffect

    data class LoadEntries(val path: String) : DataViewerSideEffect

    data class FetchRemoteFile(
        val packageName: String,
        val remotePath: String,
        val kind: RemoteFileKind,
    ) : DataViewerSideEffect

    data class Export(val databasePath: String, val uri: Uri) : DataViewerSideEffect

    // Handled by the screen

    data class RequestExport(val suggestedName: String) : DataViewerSideEffect

    data object InvalidPackageName : DataViewerSideEffect

    data object Exported : DataViewerSideEffect

    data class ShowError(val message: String?) : DataViewerSideEffect

    data object NavigateBack : DataViewerSideEffect
}
