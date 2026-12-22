package com.f0x1d.logfox.feature.crashes.presentation.list

import android.content.Context
import android.util.Log
import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.crashes.api.domain.CheckAppDisabledUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.ClearAllCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.DeleteAllCrashesByPackageNameUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.DeleteCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesGroupsFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.SyncDropboxCrashesUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.UpdateCrashesSearchQueryUseCase
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncFailureReason
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncResult
import com.f0x1d.logfox.feature.preferences.api.CrashesSort
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetCrashesSortReversedOrderFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetCrashesSortTypeFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.SetCrashesSortReversedOrderUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.SetCrashesSortTypeUseCase
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject

internal class CrashesEffectHandler
@Inject
constructor(
    private val getAllCrashesGroupsFlowUseCase: GetAllCrashesGroupsFlowUseCase,
    private val deleteAllCrashesByPackageNameUseCase: DeleteAllCrashesByPackageNameUseCase,
    private val deleteCrashUseCase: DeleteCrashUseCase,
    private val clearAllCrashesUseCase: ClearAllCrashesUseCase,
    private val checkAppDisabledUseCase: CheckAppDisabledUseCase,
    private val updateCrashesSearchQueryUseCase: UpdateCrashesSearchQueryUseCase,
    private val getCrashesSortTypeFlowUseCase: GetCrashesSortTypeFlowUseCase,
    private val setCrashesSortTypeUseCase: SetCrashesSortTypeUseCase,
    private val getCrashesSortReversedOrderFlowUseCase: GetCrashesSortReversedOrderFlowUseCase,
    private val setCrashesSortReversedOrderUseCase: SetCrashesSortReversedOrderUseCase,
    private val syncDropboxCrashesUseCase: SyncDropboxCrashesUseCase,
    @ApplicationContext private val context: Context,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : EffectHandler<CrashesSideEffect, CrashesCommand> {

    /**
     * How many pages of the crash list are in the read window.
     *
     * The window is what makes the list paged: the database is asked for
     * `pages * CrashesState.PAGE_SIZE` rows plus one, so the first frame reads a single page and
     * "load more" widens the window instead of re-reading the whole history. The counter lives
     * here rather than in the screen state because it belongs to the subscription: the Room flow
     * is re-subscribed with the new limit, while the screen only tracks `hasMore`/`loadingMore`.
     */
    private val loadedPages = MutableStateFlow(FIRST_PAGE)

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun handle(
        effect: CrashesSideEffect,
        onCommand: suspend (CrashesCommand) -> Unit,
    ) {
        when (effect) {
            is CrashesSideEffect.LoadCrashes -> {
                combine(
                    loadedPages,
                    getCrashesSortTypeFlowUseCase(),
                    getCrashesSortReversedOrderFlowUseCase(),
                ) { pages, sortType, sortInReversedOrder ->
                    WindowRequest(
                        pages = pages,
                        sortType = sortType,
                        sortInReversedOrder = sortInReversedOrder,
                    )
                }.flatMapLatest { request ->
                    // Re-subscribed for every page and sort change: the previous window query
                    // is cancelled, so a single window is ever open
                    getAllCrashesGroupsFlowUseCase(request.pages * CrashesState.PAGE_SIZE)
                        .map { window ->
                            val sorted = window.groups.let(request.sortType.sorter)
                                .let { result ->
                                    if (request.sortInReversedOrder) {
                                        result.asReversed()
                                    } else {
                                        result
                                    }
                                }

                            CrashesCommand.CrashesLoaded(
                                crashes = sorted,
                                sortType = request.sortType,
                                sortInReversedOrder = request.sortInReversedOrder,
                                hasMore = window.hasMore,
                            )
                        }
                }
                    // No distinctUntilChanged: an emission is also what clears the "loading more"
                    // flag, and equal snapshots are conflated by the state anyway
                    .flowOn(defaultDispatcher)
                    .collect { command -> onCommand(command) }
            }

            is CrashesSideEffect.LoadMoreCrashes -> {
                loadedPages.update { pages -> pages + 1 }
            }

            is CrashesSideEffect.ResetCrashesWindow -> {
                loadedPages.update { _ -> FIRST_PAGE }
            }

            is CrashesSideEffect.UpdateSearchQuery -> {
                updateCrashesSearchQueryUseCase(effect.query)
            }

            is CrashesSideEffect.UpdateSortPreferences -> {
                setCrashesSortTypeUseCase(effect.sortType)
                setCrashesSortReversedOrderUseCase(effect.sortInReversedOrder)
            }

            is CrashesSideEffect.DeleteCrashesByPackageName -> {
                deleteAllCrashesByPackageNameUseCase(effect.packageName)
            }

            is CrashesSideEffect.DeleteCrash -> {
                deleteCrashUseCase(effect.crashId)
            }

            is CrashesSideEffect.ClearAllCrashes -> {
                clearAllCrashesUseCase()
            }

            is CrashesSideEffect.CheckAppDisabled -> {
                when (effect.disabled) {
                    null -> checkAppDisabledUseCase(effect.packageName)
                    else -> checkAppDisabledUseCase(effect.packageName, effect.disabled)
                }
            }

            // Handled by the search effect handler
            is CrashesSideEffect.LoadMoreSearchedCrashes -> Unit

            // UI side effects - handled by Fragment
            is CrashesSideEffect.NavigateToCrashDetails -> Unit
            is CrashesSideEffect.NavigateToAppCrashes -> Unit
            is CrashesSideEffect.NavigateToBlacklist -> Unit
            is CrashesSideEffect.ShowMessage -> Unit

            is CrashesSideEffect.SyncDropboxCrashes -> {
                onCommand(CrashesCommand.ShowMessage(context.getString(Strings.crashes_dropbox_sync_running)))

                val text = try {
                    when (val result = syncDropboxCrashesUseCase()) {
                        is DropboxSyncResult.Success -> context.getString(
                            Strings.crashes_dropbox_sync_done,
                            result.summary.found,
                            result.summary.stored,
                            result.summary.duplicates,
                            result.summary.skipped,
                            result.summary.failed,
                        )

                        is DropboxSyncResult.Failure -> buildString {
                            append(
                                context.getString(
                                    Strings.crashes_dropbox_sync_failed,
                                    result.message,
                                ),
                            )

                            if (result.reason == DropboxSyncFailureReason.NO_PERMISSION) {
                                append('\n')
                                append(context.getString(Strings.crashes_dropbox_sync_no_permission))
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    // A failed import must not take the crash list down: it is reported as text
                    Log.w(TAG, "Failed to import the system dropbox", throwable)

                    context.getString(
                        Strings.crashes_dropbox_sync_failed,
                        throwable.message ?: throwable.javaClass.simpleName,
                    )
                }

                onCommand(CrashesCommand.ShowMessage(text))
            }
        }
    }

    /** The three inputs of one window read: how wide it is and in which order it is shown. */
    private data class WindowRequest(
        val pages: Int,
        val sortType: CrashesSort,
        val sortInReversedOrder: Boolean,
    )

    private companion object {
        const val TAG = "CrashesEffectHandler"

        const val FIRST_PAGE = 1
    }
}
