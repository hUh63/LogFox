package com.f0x1d.logfox.feature.dataviewer.presentation

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.dataviewer.api.domain.ExportDatabaseUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.FetchRemoteFileUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetDatabasePageUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetDatabaseTablesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetLocalDatabasesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetLocalSharedPreferencesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetPreferencesEntriesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.domain.ListRemoteFilesUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal class DataViewerEffectHandler @Inject constructor(
    private val getLocalDatabasesUseCase: GetLocalDatabasesUseCase,
    private val getLocalSharedPreferencesUseCase: GetLocalSharedPreferencesUseCase,
    private val listRemoteFilesUseCase: ListRemoteFilesUseCase,
    private val fetchRemoteFileUseCase: FetchRemoteFileUseCase,
    private val getDatabaseTablesUseCase: GetDatabaseTablesUseCase,
    private val getDatabasePageUseCase: GetDatabasePageUseCase,
    private val getPreferencesEntriesUseCase: GetPreferencesEntriesUseCase,
    private val exportDatabaseUseCase: ExportDatabaseUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : EffectHandler<DataViewerSideEffect, DataViewerCommand> {

    private companion object {
        const val ROWS_PER_PAGE = 100
    }

    override suspend fun handle(
        effect: DataViewerSideEffect,
        onCommand: suspend (DataViewerCommand) -> Unit,
    ) {
        when (effect) {
            is DataViewerSideEffect.LoadLocalDatabases -> {
                val databases = withContext(ioDispatcher) {
                    runCatching { getLocalDatabasesUseCase() }.getOrDefault(emptyList())
                }

                onCommand(DataViewerCommand.LocalDatabasesLoaded(databases))
            }

            is DataViewerSideEffect.LoadLocalSharedPreferences -> {
                val files = withContext(ioDispatcher) {
                    runCatching { getLocalSharedPreferencesUseCase() }.getOrDefault(emptyList())
                }

                onCommand(DataViewerCommand.LocalSharedPreferencesLoaded(files))
            }

            is DataViewerSideEffect.LoadRemoteFiles -> {
                listRemoteFilesUseCase(effect.packageName).fold(
                    onSuccess = { files -> onCommand(DataViewerCommand.RemoteFilesLoaded(files)) },
                    onFailure = { throwable -> onCommand(DataViewerCommand.Failed(throwable.localizedMessage)) },
                )
            }

            is DataViewerSideEffect.LoadTables -> {
                getDatabaseTablesUseCase(effect.databasePath).fold(
                    onSuccess = { tables ->
                        onCommand(
                            DataViewerCommand.TablesLoaded(
                                databasePath = effect.databasePath,
                                tables = tables,
                            ),
                        )
                    },
                    onFailure = { throwable -> onCommand(DataViewerCommand.Failed(throwable.localizedMessage)) },
                )
            }

            is DataViewerSideEffect.LoadPage -> {
                getDatabasePageUseCase(
                    databasePath = effect.databasePath,
                    table = effect.table,
                    offset = effect.pageIndex * ROWS_PER_PAGE,
                    limit = ROWS_PER_PAGE,
                ).fold(
                    onSuccess = { page ->
                        onCommand(
                            DataViewerCommand.PageLoaded(
                                databasePath = effect.databasePath,
                                table = effect.table,
                                pageIndex = effect.pageIndex,
                                page = page,
                            ),
                        )
                    },
                    onFailure = { throwable -> onCommand(DataViewerCommand.Failed(throwable.localizedMessage)) },
                )
            }

            is DataViewerSideEffect.LoadEntries -> {
                getPreferencesEntriesUseCase(effect.path).fold(
                    onSuccess = { entries ->
                        onCommand(
                            DataViewerCommand.EntriesLoaded(
                                path = effect.path,
                                entries = entries,
                            ),
                        )
                    },
                    onFailure = { throwable -> onCommand(DataViewerCommand.Failed(throwable.localizedMessage)) },
                )
            }

            is DataViewerSideEffect.FetchRemoteFile -> {
                fetchRemoteFileUseCase(effect.packageName, effect.remotePath).fold(
                    onSuccess = { file ->
                        onCommand(
                            DataViewerCommand.RemoteFileFetched(
                                path = file.absolutePath,
                                kind = effect.kind,
                            ),
                        )
                    },
                    onFailure = { throwable -> onCommand(DataViewerCommand.Failed(throwable.localizedMessage)) },
                )
            }

            is DataViewerSideEffect.Export -> {
                exportDatabaseUseCase(effect.databasePath, effect.uri).fold(
                    onSuccess = { onCommand(DataViewerCommand.Exported) },
                    onFailure = { throwable -> onCommand(DataViewerCommand.Failed(throwable.localizedMessage)) },
                )
            }

            // Navigation, the document picker and messages are handled by the fragment
            else -> Unit
        }
    }
}
