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
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetCrashesSortReversedOrderFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.GetCrashesSortTypeFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.SetCrashesSortReversedOrderUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.crashes.SetCrashesSortTypeUseCase
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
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
    override suspend fun handle(
        effect: CrashesSideEffect,
        onCommand: suspend (CrashesCommand) -> Unit,
    ) {
        when (effect) {
            is CrashesSideEffect.LoadCrashes -> {
                combine(
                    getAllCrashesGroupsFlowUseCase(),
                    getCrashesSortTypeFlowUseCase(),
                    getCrashesSortReversedOrderFlowUseCase(),
                ) { appCrashes, sortType, sortInReversedOrder ->
                    val sorted = appCrashes.let(sortType.sorter)
                            .let { result ->
                                if (sortInReversedOrder) {
                                    result.asReversed()
                                } else {
                                    result
                                }
                            }

                    Triple(sorted, sortType, sortInReversedOrder)
                }.distinctUntilChanged()
                    .flowOn(defaultDispatcher)
                    .collect { (crashes, sortType, sortInReversedOrder) ->
                        onCommand(
                            CrashesCommand.CrashesLoaded(
                                crashes = crashes,
                                sortType = sortType,
                                sortInReversedOrder = sortInReversedOrder,
                            ),
                        )
                    }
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

    private companion object {
        const val TAG = "CrashesEffectHandler"
    }
}
