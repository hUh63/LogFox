package com.f0x1d.logfox.feature.preferences.presentation.ui.settings

import com.f0x1d.logfox.core.tea.ReduceResult
import com.f0x1d.logfox.core.tea.Reducer
import com.f0x1d.logfox.core.tea.noSideEffects
import com.f0x1d.logfox.core.tea.withSideEffects
import com.f0x1d.logfox.feature.preferences.api.data.DateTimeSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import javax.inject.Inject

internal class PreferencesUIReducer
@Inject
constructor() : Reducer<PreferencesUIState, PreferencesUICommand, PreferencesUISideEffect> {

    private companion object {
        const val LOGS_TEXT_SIZE_MIN = 6
        const val LOGS_TEXT_SIZE_MAX = 40
    }

    override fun reduce(
        state: PreferencesUIState,
        command: PreferencesUICommand,
    ): ReduceResult<PreferencesUIState, PreferencesUISideEffect> = when (command) {
        is PreferencesUICommand.Load -> {
            state.withSideEffects(PreferencesUISideEffect.LoadPreferences)
        }

        is PreferencesUICommand.PreferencesLoaded -> {
            state
                .copy(
                    nightTheme = command.nightTheme,
                    orientationMode = command.orientationMode,
                    dateFormat = command.dateFormat.takeIf { it.isNotBlank() }
                        ?: DateTimeSettingsRepository.DATE_FORMAT_DEFAULT,
                    timeFormat = command.timeFormat.takeIf { it.isNotBlank() }
                        ?: DateTimeSettingsRepository.TIME_FORMAT_DEFAULT,
                    showLogDate = command.showLogDate,
                    showLogTime = command.showLogTime,
                    showLogUid = command.showLogUid,
                    showLogPid = command.showLogPid,
                    showLogTid = command.showLogTid,
                    showLogPackage = command.showLogPackage,
                    showLogTag = command.showLogTag,
                    showLogContent = command.showLogContent,
                    logsUpdateInterval = command.logsUpdateInterval,
                    logsTextSize = command.logsTextSize,
                    logsDisplayLimit = command.logsDisplayLimit,
                ).noSideEffects()
        }

        is PreferencesUICommand.NightThemeChanged -> {
            state.copy(nightTheme = command.themeIndex).withSideEffects(
                PreferencesUISideEffect.SaveNightTheme(command.themeIndex),
                PreferencesUISideEffect.RecreateActivity,
            )
        }

        is PreferencesUICommand.OrientationModeChanged -> {
            state.copy(orientationMode = command.mode).withSideEffects(
                PreferencesUISideEffect.SaveOrientationMode(command.mode),
            )
        }

        is PreferencesUICommand.MonetEnabledChanged -> {
            state.withSideEffects(PreferencesUISideEffect.RecreateActivity)
        }

        is PreferencesUICommand.DateFormatChanged -> {
            // Blank is not a valid pattern: SimpleDateFormat("") does not throw and renders
            // an empty column, so `?:` alone was not enough
            val format =
                command.format?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DateTimeSettingsRepository.DATE_FORMAT_DEFAULT
            state.copy(dateFormat = format).withSideEffects(
                PreferencesUISideEffect.SaveDateFormat(format),
            )
        }

        is PreferencesUICommand.TimeFormatChanged -> {
            val format =
                command.format?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DateTimeSettingsRepository.TIME_FORMAT_DEFAULT
            state.copy(timeFormat = format).withSideEffects(
                PreferencesUISideEffect.SaveTimeFormat(format),
            )
        }

        is PreferencesUICommand.LogsFormatChanged -> {
            state.withSideEffects(
                PreferencesUISideEffect.SaveLogsFormat(command.which, command.checked),
            )
        }

        is PreferencesUICommand.LogsUpdateIntervalChanged -> {
            val interval =
                command.interval ?: LogsSettingsRepository.LOGS_UPDATE_INTERVAL_DEFAULT
            state.copy(logsUpdateInterval = interval).withSideEffects(
                PreferencesUISideEffect.SaveLogsUpdateInterval(interval),
            )
        }

        is PreferencesUICommand.LogsTextSizeChanged -> {
            // 0 sp made every log line invisible ("rows exist but are empty")
            val size = (command.size ?: LogsSettingsRepository.LOGS_TEXT_SIZE_DEFAULT)
                .coerceIn(LOGS_TEXT_SIZE_MIN, LOGS_TEXT_SIZE_MAX)
            state.copy(logsTextSize = size).withSideEffects(
                PreferencesUISideEffect.SaveLogsTextSize(size),
            )
        }

        is PreferencesUICommand.LogsDisplayLimitChanged -> {
            // 0 (or an empty field, which arrives as null) means "no limit" and is the default:
            // nothing is evicted from the buffer. A positive value is a custom cap and is stored
            // as typed - the old clamp to [1000, default * 2] made every larger limit silently
            // collapse back onto the default. Negative input never reaches the store: the screen
            // rejects it with a message (see PreferencesUIFragment).
            val limit = (command.limit ?: LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED)
                .coerceAtLeast(LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED)
            state.copy(logsDisplayLimit = limit).withSideEffects(
                PreferencesUISideEffect.SaveLogsDisplayLimit(limit),
            )
        }
    }
}
