package com.f0x1d.logfox.feature.dataviewer.presentation

import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile

internal data class DataViewerState(
    val screen: DataViewerScreen = DataViewerScreen.Root,
    val backStack: List<DataViewerScreen> = emptyList(),
    val loading: Boolean = false,
    val packageName: String = "",
    val databases: List<DatabaseFile> = emptyList(),
    val sharedPreferencesFiles: List<SharedPreferencesFile> = emptyList(),
    val remoteFiles: RemoteFiles? = null,
    val databasePath: String? = null,
    val tables: List<String> = emptyList(),
    val selectedTable: String? = null,
    val pageIndex: Int = 0,
    val page: DatabaseTablePage? = null,
    val entriesPath: String? = null,
    val entries: List<PreferenceEntry> = emptyList(),
)
