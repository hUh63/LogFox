package com.f0x1d.logfox.feature.dataviewer.presentation

internal data class DataViewerViewState(
    val screen: DataViewerScreen = DataViewerScreen.Root,
    val loading: Boolean = false,
    val items: List<DataViewerRow> = emptyList(),
    /** Parts of the breadcrumb after the title of the screen: database, table, file name. */
    val path: List<String> = emptyList(),
    val packageName: String = "",
    val remoteInputVisible: Boolean = false,
    val pagerVisible: Boolean = false,
    val previousEnabled: Boolean = false,
    val nextEnabled: Boolean = false,
    val exportVisible: Boolean = false,
)
