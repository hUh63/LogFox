package com.f0x1d.logfox.feature.dataviewer.presentation

import android.net.Uri
import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFileKind
import javax.inject.Inject

internal class DataViewerReducer @Inject constructor() :
    Reducer<DataViewerState, DataViewerCommand, DataViewerSideEffect> {

    override fun reduce(
        state: DataViewerState,
        command: DataViewerCommand,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> = when (command) {
        is DataViewerCommand.PackageNameChanged ->
            state.copy(packageName = command.value).noSideEffects()

        is DataViewerCommand.ItemClicked -> itemClicked(state, command.id)

        is DataViewerCommand.LoadRemoteClicked -> loadRemoteFiles(state)

        is DataViewerCommand.BackClicked -> back(state)

        is DataViewerCommand.PreviousPageClicked -> loadPage(state, state.pageIndex - 1)

        is DataViewerCommand.NextPageClicked -> loadPage(state, state.pageIndex + 1)

        is DataViewerCommand.ExportClicked -> exportClicked(state)

        is DataViewerCommand.ExportUriSelected -> exportSelected(state, command.uri)

        is DataViewerCommand.LocalDatabasesLoaded ->
            state.copy(loading = false, databases = command.databases).noSideEffects()

        is DataViewerCommand.LocalSharedPreferencesLoaded ->
            state.copy(loading = false, sharedPreferencesFiles = command.files).noSideEffects()

        is DataViewerCommand.RemoteFilesLoaded ->
            state.copy(loading = false, remoteFiles = command.files).noSideEffects()

        is DataViewerCommand.RemoteFileFetched -> remoteFileFetched(state, command)

        is DataViewerCommand.TablesLoaded -> tablesLoaded(state, command)

        is DataViewerCommand.PageLoaded -> pageLoaded(state, command)

        is DataViewerCommand.EntriesLoaded -> entriesLoaded(state, command)

        is DataViewerCommand.Exported ->
            state.copy(loading = false).withSideEffects(DataViewerSideEffect.Exported)

        is DataViewerCommand.Failed ->
            state.copy(loading = false).withSideEffects(DataViewerSideEffect.ShowError(command.message))
    }

    private fun itemClicked(
        state: DataViewerState,
        id: String,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> = when (state.screen) {
        DataViewerScreen.Root -> when (id) {
            DataViewerRowIds.LOCAL_DATABASES -> state.copy(
                screen = DataViewerScreen.Databases,
                backStack = state.backStack + state.screen,
                loading = true,
                databases = emptyList(),
            ).withSideEffects(DataViewerSideEffect.LoadLocalDatabases)

            DataViewerRowIds.LOCAL_SHARED_PREFERENCES -> state.copy(
                screen = DataViewerScreen.SharedPreferences,
                backStack = state.backStack + state.screen,
                loading = true,
                sharedPreferencesFiles = emptyList(),
            ).withSideEffects(DataViewerSideEffect.LoadLocalSharedPreferences)

            DataViewerRowIds.REMOTE -> state.copy(
                screen = DataViewerScreen.Remote,
                backStack = state.backStack + state.screen,
                loading = false,
                remoteFiles = null,
            ).noSideEffects()

            else -> state.noSideEffects()
        }

        DataViewerScreen.Databases -> state.copy(
            screen = DataViewerScreen.Tables,
            backStack = state.backStack + state.screen,
            loading = true,
            databasePath = id,
            tables = emptyList(),
            selectedTable = null,
            pageIndex = 0,
            page = null,
        ).withSideEffects(DataViewerSideEffect.LoadTables(id))

        DataViewerScreen.Tables -> openTable(state, id)

        DataViewerScreen.SharedPreferences -> state.copy(
            screen = DataViewerScreen.Entries,
            backStack = state.backStack + state.screen,
            loading = true,
            entriesPath = id,
            entries = emptyList(),
        ).withSideEffects(DataViewerSideEffect.LoadEntries(id))

        DataViewerScreen.Remote -> remoteItemClicked(state, id)

        DataViewerScreen.Rows, DataViewerScreen.Entries -> state.noSideEffects()
    }

    private fun openTable(
        state: DataViewerState,
        table: String,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val databasePath = state.databasePath ?: return state.noSideEffects()

        return state.copy(
            screen = DataViewerScreen.Rows,
            backStack = state.backStack + state.screen,
            loading = true,
            selectedTable = table,
            pageIndex = 0,
            page = null,
        ).withSideEffects(
            DataViewerSideEffect.LoadPage(
                databasePath = databasePath,
                table = table,
                pageIndex = 0,
            ),
        )
    }

    private fun remoteItemClicked(
        state: DataViewerState,
        id: String,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val packageName = state.packageName.trim()

        val (path, kind) = when {
            id.startsWith(DataViewerRowIds.REMOTE_DATABASE_PREFIX) ->
                id.removePrefix(DataViewerRowIds.REMOTE_DATABASE_PREFIX) to RemoteFileKind.Database

            id.startsWith(DataViewerRowIds.REMOTE_SHARED_PREFERENCES_PREFIX) ->
                id.removePrefix(DataViewerRowIds.REMOTE_SHARED_PREFERENCES_PREFIX) to RemoteFileKind.SharedPreferences

            else -> return state.noSideEffects()
        }

        if (packageName.isEmpty()) return state.withSideEffects(DataViewerSideEffect.InvalidPackageName)

        return state.copy(loading = true).withSideEffects(
            DataViewerSideEffect.FetchRemoteFile(
                packageName = packageName,
                remotePath = path,
                kind = kind,
            ),
        )
    }

    private fun loadRemoteFiles(state: DataViewerState): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val packageName = state.packageName.trim()

        if (packageName.isEmpty()) return state.withSideEffects(DataViewerSideEffect.InvalidPackageName)

        return state.copy(loading = true, remoteFiles = null).withSideEffects(
            DataViewerSideEffect.LoadRemoteFiles(packageName),
        )
    }

    private fun loadPage(
        state: DataViewerState,
        pageIndex: Int,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val databasePath = state.databasePath
        val table = state.selectedTable

        if (databasePath == null || table == null || pageIndex < 0) return state.noSideEffects()

        // The page index only moves when the page really arrived: moving it up front left the
        // pager one page ahead of the rows on screen after a failed load
        return state.copy(loading = true).withSideEffects(
            DataViewerSideEffect.LoadPage(
                databasePath = databasePath,
                table = table,
                pageIndex = pageIndex,
            ),
        )
    }

    private fun back(state: DataViewerState): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val previous = state.backStack.lastOrNull()
            ?: return state.withSideEffects(DataViewerSideEffect.NavigateBack)

        return state.copy(
            screen = previous,
            backStack = state.backStack.dropLast(1),
            loading = false,
        ).noSideEffects()
    }

    private fun exportClicked(state: DataViewerState): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val databasePath = state.databasePath ?: return state.noSideEffects()

        val name = databasePath.substringAfterLast('/')
        val suggestedName = if (name.endsWith(DATABASE_EXTENSION)) name else name + DATABASE_EXTENSION

        return state.withSideEffects(DataViewerSideEffect.RequestExport(suggestedName))
    }

    private fun exportSelected(
        state: DataViewerState,
        uri: Uri,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> {
        val databasePath = state.databasePath ?: return state.noSideEffects()

        return state.copy(loading = true).withSideEffects(
            DataViewerSideEffect.Export(databasePath = databasePath, uri = uri),
        )
    }

    private fun remoteFileFetched(
        state: DataViewerState,
        command: DataViewerCommand.RemoteFileFetched,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> = when (command.kind) {
        RemoteFileKind.Database -> state.copy(
            screen = DataViewerScreen.Tables,
            backStack = state.backStack + state.screen,
            loading = true,
            databasePath = command.path,
            tables = emptyList(),
            selectedTable = null,
            pageIndex = 0,
            page = null,
        ).withSideEffects(DataViewerSideEffect.LoadTables(command.path))

        RemoteFileKind.SharedPreferences -> state.copy(
            screen = DataViewerScreen.Entries,
            backStack = state.backStack + state.screen,
            loading = true,
            entriesPath = command.path,
            entries = emptyList(),
        ).withSideEffects(DataViewerSideEffect.LoadEntries(command.path))
    }

    private fun tablesLoaded(
        state: DataViewerState,
        command: DataViewerCommand.TablesLoaded,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> =
        if (state.databasePath == command.databasePath && state.screen == DataViewerScreen.Tables) {
            state.copy(loading = false, tables = command.tables).noSideEffects()
        } else {
            state.noSideEffects()
        }

    private fun pageLoaded(
        state: DataViewerState,
        command: DataViewerCommand.PageLoaded,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> =
        if (
            state.databasePath == command.databasePath &&
            state.selectedTable == command.table &&
            state.screen == DataViewerScreen.Rows
        ) {
            state.copy(
                loading = false,
                pageIndex = command.pageIndex,
                page = command.page,
            ).noSideEffects()
        } else {
            state.noSideEffects()
        }

    private fun entriesLoaded(
        state: DataViewerState,
        command: DataViewerCommand.EntriesLoaded,
    ): ReduceResult<DataViewerState, DataViewerSideEffect> =
        if (state.entriesPath == command.path && state.screen == DataViewerScreen.Entries) {
            state.copy(loading = false, entries = command.entries).noSideEffects()
        } else {
            state.noSideEffects()
        }

    private companion object {
        const val DATABASE_EXTENSION = ".db"
    }
}
