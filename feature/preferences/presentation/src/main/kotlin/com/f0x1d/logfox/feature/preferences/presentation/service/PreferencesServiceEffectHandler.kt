package com.f0x1d.logfox.feature.preferences.presentation.service

import android.content.Context
import android.util.Log
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate
import com.f0x1d.logfox.feature.preferences.api.domain.terminal.GetSelectedTerminalTypeFlowUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.terminal.SetSelectedTerminalTypeUseCase
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

internal class PreferencesServiceEffectHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val getSelectedTerminalTypeFlowUseCase: GetSelectedTerminalTypeFlowUseCase,
    private val setSelectedTerminalTypeUseCase: SetSelectedTerminalTypeUseCase,
    private val terminals: Map<TerminalType, @JvmSuppressWildcards Terminal>,
    private val loggingServiceDelegate: LoggingServiceDelegate,
) : EffectHandler<PreferencesServiceSideEffect, PreferencesServiceCommand> {

    override suspend fun handle(
        effect: PreferencesServiceSideEffect,
        onCommand: suspend (PreferencesServiceCommand) -> Unit,
    ) {
        when (effect) {
            is PreferencesServiceSideEffect.LoadPreferences -> {
                getSelectedTerminalTypeFlowUseCase().collect { selectedType ->
                    onCommand(
                        PreferencesServiceCommand.PreferencesLoaded(
                            selectedTerminalType = selectedType,
                            terminalNames = TerminalType.entries.map { type ->
                                context.getString(terminals.getValue(type).title)
                            },
                        ),
                    )
                }
            }

            is PreferencesServiceSideEffect.CheckTerminalSupport -> {
                val terminal = terminals.getValue(effect.type)
                // Visible in LogFox itself (logcat tag below): "the switch does nothing" can
                // then be told apart from "the backend is not available on this device".
                // Interactive on purpose: this runs because the user picked the backend, so
                // the missing permission prompt is the expected answer here.
                val supported = terminal.ensureAccess()

                Log.d(TERMINAL_LOG_TAG, "isSupported(${effect.type}) = $supported")

                if (supported) {
                    onCommand(PreferencesServiceCommand.TerminalSupported(effect.type, requestId = effect.requestId))
                } else {
                    onCommand(PreferencesServiceCommand.TerminalNotSupported(effect.type, requestId = effect.requestId))
                }
            }

            is PreferencesServiceSideEffect.RestartLogging -> {
                Log.d(TERMINAL_LOG_TAG, "restarting logging service")

                loggingServiceDelegate.restartLogging()
            }

            is PreferencesServiceSideEffect.ApplyTerminalType -> {
                Log.d(TERMINAL_LOG_TAG, "applying backend ${effect.type}")

                // Order matters: the service reads this preference when it restarts
                setSelectedTerminalTypeUseCase(effect.type)
                loggingServiceDelegate.restartLogging()
            }

            // UI side effects - handled by Fragment
            is PreferencesServiceSideEffect.ShowTerminalChangedToast -> {
                Unit
            }

            is PreferencesServiceSideEffect.ShowTerminalRestartDialog -> {
                Unit
            }

            is PreferencesServiceSideEffect.ShowTerminalUnavailableToast -> {
                Unit
            }

            is PreferencesServiceSideEffect.ShowAndroid13WarningDialog -> {
                Unit
            }
        }
    }

    private companion object {
        const val TERMINAL_LOG_TAG = "LogFoxTerminal"
    }
}
