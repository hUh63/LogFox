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
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class AppCrashesEffectHandler @Inject constructor(
    @PackageName private val packageName: String,
    private val getAllCrashesFlowUseCase: GetAllCrashesFlowUseCase,
    private val deleteCrashUseCase: DeleteCrashUseCase,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : EffectHandler<AppCrashesSideEffect, AppCrashesCommand> {

    override suspend fun handle(
        effect: AppCrashesSideEffect,
        onCommand: suspend (AppCrashesCommand) -> Unit,
    ) {
        when (effect) {
            is AppCrashesSideEffect.LoadCrashes -> {
                // Filtered in SQL: the screen used to read every crash of every app and then
                // drop all but one package in memory
                getAllCrashesFlowUseCase(packageName)
                    .map { crashes ->
                        crashes.map { AppCrashesCount(it) }
                    }
                    .flowOn(defaultDispatcher)
                    .collect { crashes ->
                        // A single failing emission used to cancel the collector, and the list
                        // silently stopped updating for the rest of its lifetime
                        try {
                            onCommand(AppCrashesCommand.CrashesLoaded(crashes))
                        } catch (throwable: Throwable) {
                            if (throwable is CancellationException) throw throwable
                            Log.e("AppCrashes", "Failed to handle a crashes update", throwable)
                        }
                    }
            }

            is AppCrashesSideEffect.DeleteCrash -> {
                deleteCrashUseCase(effect.crashId)
            }

            // UI side effects - handled by Fragment
            is AppCrashesSideEffect.NavigateToCrashDetails -> Unit
        }
    }
}
