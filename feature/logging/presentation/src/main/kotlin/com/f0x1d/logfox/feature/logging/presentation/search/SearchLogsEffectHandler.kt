package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.logging.api.domain.GetCaseSensitiveFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetQueryFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeFlowUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateCaseSensitiveUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateQueryUseCase
import com.f0x1d.logfox.feature.logging.api.domain.UpdateSearchModeUseCase
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

internal class SearchLogsEffectHandler @Inject constructor(
    private val getQueryFlowUseCase: GetQueryFlowUseCase,
    private val updateQueryUseCase: UpdateQueryUseCase,
    private val getCaseSensitiveFlowUseCase: GetCaseSensitiveFlowUseCase,
    private val updateCaseSensitiveUseCase: UpdateCaseSensitiveUseCase,
    private val getSearchModeFlowUseCase: GetSearchModeFlowUseCase,
    private val updateSearchModeUseCase: UpdateSearchModeUseCase,
    private val searchHistoryStore: SearchHistoryStore,
) : EffectHandler<SearchLogsSideEffect, SearchLogsCommand> {

    override suspend fun handle(
        effect: SearchLogsSideEffect,
        onCommand: suspend (SearchLogsCommand) -> Unit,
    ) {
        when (effect) {
            is SearchLogsSideEffect.LoadQuery -> {
                getQueryFlowUseCase().collect { query ->
                    // Same guard as LogsEffectHandler: one failing emission must not kill
                    // the collection for the rest of the screen's life
                    runCatching { onCommand(SearchLogsCommand.QueryLoaded(query)) }
                        .onFailure { throwable ->
                            if (throwable is CancellationException) throw throwable
                            throwable.printStackTrace()
                        }
                }
            }

            is SearchLogsSideEffect.SaveQuery -> {
                updateQueryUseCase(effect.query)
            }

            is SearchLogsSideEffect.LoadCaseSensitive -> {
                getCaseSensitiveFlowUseCase().collect { caseSensitive ->
                    runCatching { onCommand(SearchLogsCommand.CaseSensitiveLoaded(caseSensitive)) }
                        .onFailure { throwable ->
                            if (throwable is CancellationException) throw throwable
                            throwable.printStackTrace()
                        }
                }
            }

            is SearchLogsSideEffect.SaveCaseSensitive -> {
                updateCaseSensitiveUseCase(effect.caseSensitive)
            }

            is SearchLogsSideEffect.LoadSearchMode -> {
                getSearchModeFlowUseCase().collect { mode ->
                    runCatching { onCommand(SearchLogsCommand.SearchModeLoaded(mode)) }
                        .onFailure { throwable ->
                            if (throwable is CancellationException) throw throwable
                            throwable.printStackTrace()
                        }
                }
            }

            is SearchLogsSideEffect.SaveSearchMode -> {
                updateSearchModeUseCase(effect.mode)
            }

            is SearchLogsSideEffect.LoadHistory -> {
                // Never on the main thread: the first SharedPreferences read of a process is a
                // synchronous file read, and the panel is opened from a tap
                val entries = searchHistoryStore.load()
                onCommand(SearchLogsCommand.HistoryLoaded(entries))
            }

            is SearchLogsSideEffect.SaveHistoryEntry -> {
                // The store answers with the list it just wrote (deduplicated, newest first,
                // capped), so the chips are always what a re-opened panel would show
                val entries = searchHistoryStore.add(effect.query, effect.mode)
                onCommand(SearchLogsCommand.HistoryLoaded(entries))
            }

            is SearchLogsSideEffect.ClearHistory -> {
                val entries = searchHistoryStore.clear()
                onCommand(SearchLogsCommand.HistoryLoaded(entries))
            }

            // UI side effects - handled by Fragment
            is SearchLogsSideEffect.Dismiss -> Unit
        }
    }
}
