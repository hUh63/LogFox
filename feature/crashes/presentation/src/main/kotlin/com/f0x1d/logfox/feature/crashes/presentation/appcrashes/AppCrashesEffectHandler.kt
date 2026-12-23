package com.f0x1d.logfox.feature.crashes.presentation.appcrashes

import android.util.Log
import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.crashes.api.domain.DeleteCrashUseCase
import com.f0x1d.logfox.feature.crashes.api.domain.GetAllCrashesFlowUseCase
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.crashes.presentation.appcrashes.di.PackageName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject

internal class AppCrashesEffectHandler @Inject constructor(
    @PackageName private val packageName: String,
    private val getAllCrashesFlowUseCase: GetAllCrashesFlowUseCase,
    private val deleteCrashUseCase: DeleteCrashUseCase,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : EffectHandler<AppCrashesSideEffect, AppCrashesCommand> {

    /**
     * How many pages of this package's crashes are in the read window.
     *
     * The window is what makes the screen paged: the database is asked for
     * `pages * AppCrashesState.PAGE_SIZE` rows plus one, so the first frame reads a single page
     * and "load more" widens the window instead of re-reading every crash of the app. The
     * counter lives here rather than in the screen state because it belongs to the
     * subscription: the Room flow is re-subscribed with the new limit, while the screen only
     * tracks `hasMore`/`loadingMore`.
     */
    private val loadedPages = MutableStateFlow(FIRST_PAGE)

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun handle(
        effect: AppCrashesSideEffect,
        onCommand: suspend (AppCrashesCommand) -> Unit,
    ) {
        when (effect) {
            is AppCrashesSideEffect.LoadCrashes -> {
                // Filtered and capped in SQL: the screen used to read every crash of every app
                // and then drop all but one package in memory, and it still read all of that
                // package's rows even when the first screenful was all the user saw
                loadedPages.flatMapLatest { pages ->
                    // Re-subscribed for every page: the previous window query is cancelled, so
                    // a single window is ever open
                    getAllCrashesFlowUseCase
                        .byPackageAsFlow(packageName, pages * AppCrashesState.PAGE_SIZE)
                        .map { window ->
                            AppCrashesCommand.CrashesLoaded(
                                crashes = window.crashes.map { crash -> AppCrashesCount(crash) },
                                hasMore = window.hasMore,
                            )
                        }
                }
                    // No distinctUntilChanged: an emission is also what clears the "loading
                    // more" flag, and equal snapshots are conflated by the state anyway
                    .flowOn(defaultDispatcher)
                    .collect { command ->
                        // A single failing emission used to cancel the collector, and the list
                        // silently stopped updating for the rest of its lifetime
                        try {
                            onCommand(command)
                        } catch (throwable: Throwable) {
                            if (throwable is CancellationException) throw throwable
                            Log.e("AppCrashes", "Failed to handle a crashes update", throwable)
                        }
                    }
            }

            is AppCrashesSideEffect.LoadMore -> {
                loadedPages.update { pages -> pages + 1 }
            }

            is AppCrashesSideEffect.DeleteCrash -> {
                deleteCrashUseCase(effect.crashId)
            }

            // UI side effects - handled by Fragment
            is AppCrashesSideEffect.NavigateToCrashDetails -> Unit
        }
    }

    private companion object {
        const val FIRST_PAGE = 1
    }
}
