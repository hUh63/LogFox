package com.f0x1d.logfox.feature.crashes.presentation.list

import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetCrashesSearchQueryFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.preferences.api.CrashesSort
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetCrashesSortReversedOrderFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetCrashesSortTypeFlowUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

internal class CrashesSearchEffectHandler @Inject constructor(
    private val getAllCrashesFlowUseCase: GetAllCrashesFlowUseCase,
    private val getCrashesSearchQueryFlowUseCase: GetCrashesSearchQueryFlowUseCase,
    private val getCrashesSortTypeFlowUseCase: GetCrashesSortTypeFlowUseCase,
    private val getCrashesSortReversedOrderFlowUseCase: GetCrashesSortReversedOrderFlowUseCase,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : EffectHandler<CrashesSideEffect, CrashesCommand> {

    /** Pages of search results currently in the read window; see [CrashesEffectHandler]. */
    private val loadedPages = MutableStateFlow(FIRST_PAGE)

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun handle(
        effect: CrashesSideEffect,
        onCommand: suspend (CrashesCommand) -> Unit,
    ) {
        when (effect) {
            is CrashesSideEffect.LoadCrashes -> coroutineScope {
                // A new query starts over at the first page: keeping the window would read and
                // show several pages of the query the user already replaced
                launch {
                    getCrashesSearchQueryFlowUseCase()
                        .distinctUntilChanged()
                        .collect { loadedPages.update { _ -> FIRST_PAGE } }
                }

                // Results used to ignore the sort setting entirely: the main list was
                // ordered by the chosen key while search results stayed ordered by time.
                // The filter, the row cap and the time order now run in SQLite, only the
                // chosen order is applied to the loaded window
                combine(
                    getCrashesSearchQueryFlowUseCase(),
                    loadedPages,
                    getCrashesSortTypeFlowUseCase(),
                    getCrashesSortReversedOrderFlowUseCase(),
                ) { query, pages, sortType, sortInReversedOrder ->
                    WindowRequest(
                        query = query,
                        pages = pages,
                        sortType = sortType,
                        sortInReversedOrder = sortInReversedOrder,
                    )
                }.flatMapLatest { request ->
                    getAllCrashesFlowUseCase.searchAsFlow(
                        query = request.query,
                        limit = request.pages * CrashesState.PAGE_SIZE,
                    ).map { window ->
                        val sorted = window.crashes
                            .map { crash -> AppCrashesCount(crash) }
                            .let(request.sortType.sorter)
                            .let { result ->
                                if (request.sortInReversedOrder) {
                                    result.asReversed()
                                } else {
                                    result
                                }
                            }

                        CrashesCommand.SearchedCrashesLoaded(
                            searchedCrashes = sorted,
                            hasMore = window.hasMore,
                        )
                    }
                }
                    .flowOn(defaultDispatcher)
                    .collect { command -> onCommand(command) }
            }

            is CrashesSideEffect.LoadMoreSearchedCrashes -> {
                loadedPages.update { pages -> pages + 1 }
            }

            is CrashesSideEffect.ResetCrashesWindow -> {
                loadedPages.update { _ -> FIRST_PAGE }
            }

            else -> {
                // Handled by other effect handlers
            }
        }
    }

    /** The four inputs of one search window read. */
    private data class WindowRequest(
        val query: String,
        val pages: Int,
        val sortType: CrashesSort,
        val sortInReversedOrder: Boolean,
    )

    private companion object {
        const val FIRST_PAGE = 1
    }
}
