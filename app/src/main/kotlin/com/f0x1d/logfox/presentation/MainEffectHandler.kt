package com.f0x1d.logfox.presentation

import android.content.Context
import android.content.Intent
import com.f0x1d.logfox.core.compat.startForegroundServiceAvailable
import com.f0x1d.logfox.core.context.hasPermissionToReadLogs
import com.f0x1d.logfox.core.tea.EffectHandler
import com.f0x1d.logfox.feature.logging.api.presentation.LoggingServiceDelegate
import com.f0x1d.logfox.feature.logging.presentation.service.LoggingService
import com.f0x1d.logfox.feature.preferences.api.domain.notifications.SetAskedNotificationsPermissionUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.notifications.SetNotificationSettingsHintShownUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.service.GetStopLoggingOnBackExitUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject

internal class MainEffectHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val setAskedNotificationsPermissionUseCase: SetAskedNotificationsPermissionUseCase,
    private val setNotificationSettingsHintShownUseCase: SetNotificationSettingsHintShownUseCase,
    private val getStopLoggingOnBackExitUseCase: GetStopLoggingOnBackExitUseCase,
    private val loggingServiceDelegate: LoggingServiceDelegate,
) : EffectHandler<MainSideEffect, MainCommand> {

    override suspend fun handle(effect: MainSideEffect, onCommand: suspend (MainCommand) -> Unit) {
        when (effect) {
            MainSideEffect.StartLoggingServiceIfNeeded -> {
                if (!context.hasPermissionToReadLogs) {
                    onCommand(MainCommand.ShowSetup)
                } else {
                    // A failed start (background-start restriction, dead Shizuku/root backend)
                    // used to swallow the exception and leave the user on an empty log list
                    // with no explanation and no way to reach the setup screen
                    val started = runCatching {
                        Intent(context, LoggingService::class.java).let {
                            if (startForegroundServiceAvailable) {
                                context.startForegroundService(it)
                            } else {
                                context.startService(it)
                            }
                        }
                    }.onFailure { throwable ->
                        Timber.e(throwable, "Failed to start the logging service")
                    }.isSuccess

                    if (!started) onCommand(MainCommand.ShowSetup)
                }
            }

            MainSideEffect.SaveNotificationsPermissionAsked -> {
                setAskedNotificationsPermissionUseCase(true)
            }

            MainSideEffect.SaveNotificationSettingsHintShown -> {
                setNotificationSettingsHintShownUseCase(true)
            }

            MainSideEffect.HandleBackExit -> {
                // The preference means "stop logging when leaving the app", not "never leave
                // the app": returning here without finishing kept the user stuck on the setup
                // screen (and on any root destination) whenever it was enabled.
                if (getStopLoggingOnBackExitUseCase()) {
                    loggingServiceDelegate.killService()
                }

                onCommand(MainCommand.FinishActivityRequested)
            }

            MainSideEffect.FinishActivity -> Unit // Handled by Activity

            MainSideEffect.OpenSetup -> Unit // Handled by Activity
        }
    }
}
