package com.f0x1d.logfox.feature.dataviewer.presentation

import com.f0x1d.logfox.core.tea.ViewStateMapper
import javax.inject.Inject

internal class DataViewerViewStateMapper @Inject constructor() :
    ViewStateMapper<DataViewerState, DataViewerViewState> {

    override fun map(state: DataViewerState) = DataViewerViewState(
        screen = state.screen,
        loading = state.loading,
        items = items(state),
        path = path(state),
        packageName = state.packageName,
        remoteInputVisible = state.screen == DataViewerScreen.Remote,
        pagerVisible = state.screen == DataViewerScreen.Rows,
        previousEnabled = state.screen == DataViewerScreen.Rows && state.pageIndex > 0 && !state.loading,
        nextEnabled = state.screen == DataViewerScreen.Rows && state.page?.hasMore == true && !state.loading,
        exportVisible = state.databasePath != null && (
            state.screen == DataViewerScreen.Tables || state.screen == DataViewerScreen.Rows
            ),
    )

    private fun items(state: DataViewerState): List<DataViewerRow> = when (state.screen) {
        DataViewerScreen.Root -> listOf(
            rootRow(DataViewerRowIds.LOCAL_DATABASES),
            rootRow(DataViewerRowIds.LOCAL_SHARED_PREFERENCES),
            rootRow(DataViewerRowIds.REMOTE),
        )

        DataViewerScreen.Databases -> state.databases.map { database ->
            DataViewerRow(
                id = database.path,
                title = database.name,
                subtitle = formatSize(database.sizeBytes),
            )
        }

        DataViewerScreen.Tables -> state.tables.map { table ->
            DataViewerRow(
                id = table,
                title = table,
                subtitle = null,
            )
        }

        DataViewerScreen.Rows -> rows(state)

        DataViewerScreen.SharedPreferences -> state.sharedPreferencesFiles.map { file ->
            DataViewerRow(
                id = file.path,
                title = file.name,
                subtitle = formatSize(file.sizeBytes),
            )
        }

        DataViewerScreen.Entries -> state.entries.map { entry ->
            DataViewerRow(
                id = entry.key,
                title = "${entry.key} = ${entry.value}",
                subtitle = "(${entry.type})",
            )
        }

        DataViewerScreen.Remote -> {
            val files = state.remoteFiles

            if (files == null) {
                emptyList()
            } else {
                files.databases.map { file ->
                    DataViewerRow(
                        id = DataViewerRowIds.REMOTE_DATABASE_PREFIX + file.path,
                        title = file.name,
                        subtitle = null,
                    )
                } + files.sharedPreferences.map { file ->
                    DataViewerRow(
                        id = DataViewerRowIds.REMOTE_SHARED_PREFERENCES_PREFIX + file.path,
                        title = file.name,
                        subtitle = null,
                    )
                }
            }
        }
    }

    /** The three entry points of the root screen are labelled by the view holder. */
    private fun rootRow(id: String) = DataViewerRow(id = id, title = "", subtitle = null)

    private fun rows(state: DataViewerState): List<DataViewerRow> {
        val page = state.page ?: return emptyList()

        return page.rows.mapIndexed { index, row ->
            DataViewerRow(
                id = "row:${state.pageIndex}:$index",
                title = page.columns.mapIndexed { columnIndex, column ->
                    "$column = ${row.getOrElse(columnIndex) { "" }}"
                }.joinToString(separator = "\n"),
                subtitle = null,
            )
        }
    }

    private fun path(state: DataViewerState): List<String> = when (state.screen) {
        DataViewerScreen.Tables -> listOfNotNull(state.databasePath?.substringAfterLast('/'))

        DataViewerScreen.Rows -> listOfNotNull(
            state.databasePath?.substringAfterLast('/'),
            state.selectedTable,
        )

        DataViewerScreen.Entries -> listOfNotNull(state.entriesPath?.substringAfterLast('/'))

        DataViewerScreen.Remote -> listOfNotNull(state.remoteFiles?.packageName)

        else -> emptyList()
    }

    private fun formatSize(sizeBytes: Long): String = when {
        sizeBytes >= MEGABYTE -> "${sizeBytes / MEGABYTE} MB"

        sizeBytes >= KILOBYTE -> "${sizeBytes / KILOBYTE} KB"

        else -> "$sizeBytes B"
    }

    private companion object {
        const val KILOBYTE = 1024L

        const val MEGABYTE = 1024L * 1024L
    }
}
