package com.f0x1d.logfox.feature.logging.presentation.service

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.core.context.EXIT_APP_INTENT_ID
import com.f0x1d.logfox.core.context.OPEN_APP_INTENT_ID
import com.f0x1d.logfox.core.context.activityManager
import com.f0x1d.logfox.core.context.makeServicePendingIntent
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.tea.Store
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.logging.api.domain.SurvivalLogSink
import com.f0x1d.logfox.feature.notifications.api.LOGGING_STATUS_CHANNEL_ID
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import kotlin.system.exitProcess

@AndroidEntryPoint
class LoggingService : LifecycleService() {

    companion object {
        const val ACTION_RESTART_LOGGING = "logfox.RESTART_LOGGING"
        const val ACTION_CLEAR_LOGS = "logfox.CLEAR_LOGS"
        const val ACTION_KILL_SERVICE = "logfox.KILL_SERVICE"

        /** Idempotent heal request sent whenever the app returns to the foreground. */
        const val ACTION_ENSURE_LOGGING = "logfox.ENSURE_LOGGING"

        // Must be positive: -1 is rejected by some OEM implementations of startForeground
        private const val NOTIFICATION_ID = 0x10F0

        /** Upper bound for stopping the detached writer during exit. */
        private const val KILL_SINK_TIMEOUT_MS = 1_200L
    }

    private val binder = LocalBinder()

    @Inject
    lateinit var mainActivityPendingIntentProvider: MainActivityPendingIntentProvider

    @Inject
    internal lateinit var storeFactory: LoggingServiceStoreFactory

    @Inject
    internal lateinit var survivalLogSink: SurvivalLogSink

    private lateinit var store: Store<LoggingServiceState, LoggingServiceCommand, LoggingServiceSideEffect>

    override fun onCreate() {
        super.onCreate()

        if (!ensureForeground()) return

        store = storeFactory.create(lifecycleScope)

        // Observe side effects for UI handling
        lifecycleScope.launch {
            store.sideEffects.collect { sideEffect ->
                // One bad side effect (toast restrictions, task removal security error) used
                // to kill the only consumer: after that the notification "exit" action and
                // every toast stopped working for the rest of the service lifetime
                runCatching { handleSideEffect(sideEffect) }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable

                        Timber.e(throwable, "Failed to handle side effect")
                    }
            }
        }

        // Start logging
        store.send(LoggingServiceCommand.StartLogging)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // startForegroundService() requires startForeground() within 5 seconds on every
        // start, not only in onCreate (the instance may already exist, or the first
        // notification may have failed to build)
        if (!ensureForeground() || !::store.isInitialized) return START_NOT_STICKY

        Timber.d("got command ${intent?.action}")
        when (intent?.action) {
            ACTION_RESTART_LOGGING -> store.send(LoggingServiceCommand.RestartLogging)
            ACTION_CLEAR_LOGS -> clearLogs()
            ACTION_ENSURE_LOGGING -> store.send(LoggingServiceCommand.EnsureLogging)
            ACTION_KILL_SERVICE -> store.send(LoggingServiceCommand.KillService)

            // System re-created the service (or someone started it without an action).
            // StartLogging is idempotent in the reducer: it only selects a terminal when no
            // session is active, so the duplicate from onCreate costs nothing.
            null -> store.send(LoggingServiceCommand.StartLogging)
        }

        // STICKY: when the process is reaped under memory pressure (another app eating all
        // RAM makes lmkd kill everything it can) the system recreates the service once memory
        // frees up. The collector restarts and the shell-side survival sink fills the gap.
        // Explicit stop paths (exit action, "stop on back exit") call stopSelf/exitProcess,
        // which cancels a sticky restart.
        return START_STICKY
    }

    private fun ensureForeground(): Boolean {
        // A failed notification must not crash the service, but staying alive is not an option
        // either: startForegroundService() gives the service ~5 s to enter the foreground and
        // the system killed the process with ForegroundServiceDidNotStartInTimeException,
        // which looked like a random crash instead of "the notification could not be shown".
        // The result is returned: the caller must not go on to start collection (which would
        // also spawn the detached survival logcat writer) once the service is stopping.
        return runCatching { startForeground(NOTIFICATION_ID, notification()) }
            .onFailure { throwable ->
                Timber.e(throwable, "Failed to enter foreground, stopping the service")

                stopSelf()
            }
            .isSuccess
    }

    private fun clearLogs() {
        store.send(LoggingServiceCommand.ClearLogs)
    }

    private suspend fun handleSideEffect(sideEffect: LoggingServiceSideEffect) {
        when (sideEffect) {
            is LoggingServiceSideEffect.ShowToast -> {
                toast(sideEffect.message)
            }

            is LoggingServiceSideEffect.PerformKillService -> {
                killApp()
            }

            // Business logic side effects - handled by EffectHandler, ignored here
            else -> Unit
        }
    }

    private fun notification() = NotificationCompat.Builder(this, LOGGING_STATUS_CHANNEL_ID)
        .setContentTitle(getString(Strings.logging))
        .setSmallIcon(Icons.ic_logfox)
        .setOngoing(true)
        .setContentIntent(mainActivityPendingIntentProvider.provide(OPEN_APP_INTENT_ID))
        .addAction(
            Icons.ic_clear,
            getString(Strings.exit),
            makeServicePendingIntent<LoggingService>(EXIT_APP_INTENT_ID) {
                action = ACTION_KILL_SERVICE
            },
        )
        .build()

    private suspend fun killApp() {
        Timber.d("killing app")

        try {
            // The exit is explicit: stop the detached survival writer too (bounded so the
            // exit never waits on a dead binder)
            withTimeoutOrNull(KILL_SINK_TIMEOUT_MS) {
                try {
                    survivalLogSink.stopActive()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    Timber.w(throwable, "Failed to stop the survival log sink on exit")
                }
            }

            // Every step is isolated and the store is cancelled last. Cancelling it first
            // closed the side effect channel, so an exception from finishAndRemoveTask()
            // or stopForeground() (OEM/Android 14 security checks) left a foreground
            // service that advertised "recording" while collecting nothing, with the
            // notification actions dead and exitProcess() never reached.
            runCatching {
                activityManager.appTasks.forEach {
                    it.finishAndRemoveTask()
                }
            }
            runCatching {
                ServiceCompat.stopForeground(this@LoggingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            runCatching { stopSelf() }
            runCatching { store.cancel() }
        } finally {
            exitProcess(0)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // onCreate stops early when startForeground fails; cancelling an uninitialized store
        // threw UninitializedPropertyAccessException from onDestroy and crashed the process
        if (::store.isInitialized) store.cancel()
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    inner class LocalBinder : Binder() {
        val service: LoggingService get() = this@LoggingService
    }
}
