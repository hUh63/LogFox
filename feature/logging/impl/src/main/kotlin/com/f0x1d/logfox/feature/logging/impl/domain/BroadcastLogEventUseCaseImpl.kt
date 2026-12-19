package com.f0x1d.logfox.feature.logging.impl.domain

import android.content.Context
import android.content.Intent
import com.f0x1d.logfox.feature.logging.api.domain.BroadcastLogEventUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.ServiceSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

internal class BroadcastLogEventUseCaseImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val serviceSettingsRepository: ServiceSettingsRepository,
) : BroadcastLogEventUseCase {

    private companion object {
        // Logcat can produce thousands of lines per second, sending all of them would
        // melt both LogFox and the receiving automation app
        const val MAX_EVENTS_PER_SECOND = 50

        const val ENABLED_CACHE_NANOS = 5_000_000_000L
    }

    private var windowStart = 0L
    private var sentInWindow = 0

    // This runs for every parsed log line: calling the repository built a new Preference plus
    // PreferenceStateFlow and read SharedPreferences per line (thousands of times a second).
    // Same short TTL as the display-limit cache.
    @Volatile
    private var cachedEnabled: Boolean? = null

    @Volatile
    private var cachedEnabledAt = 0L

    override fun invoke(logLine: LogLine) {
        val nowNanos = System.nanoTime()

        val enabled = cachedEnabled?.takeIf { nowNanos - cachedEnabledAt < ENABLED_CACHE_NANOS }
            ?: serviceSettingsRepository.broadcastLogEvents().value.also {
                cachedEnabled = it
                cachedEnabledAt = nowNanos
            }

        if (!enabled) return

        val now = System.currentTimeMillis()

        if (now - windowStart >= 1_000L) {
            windowStart = now
            sentInWindow = 0
        }

        if (sentInWindow >= MAX_EVENTS_PER_SECOND) return

        sentInWindow++

        val intent = Intent(BroadcastLogEventUseCase.ACTION).apply {
            putExtra(BroadcastLogEventUseCase.EXTRA_LEVEL, logLine.level.name)
            putExtra(BroadcastLogEventUseCase.EXTRA_TAG, logLine.tag)
            putExtra(BroadcastLogEventUseCase.EXTRA_CONTENT, logLine.content)
            putExtra(BroadcastLogEventUseCase.EXTRA_PACKAGE, logLine.packageName)
            putExtra(BroadcastLogEventUseCase.EXTRA_UID, logLine.uid)
            putExtra(BroadcastLogEventUseCase.EXTRA_PID, logLine.pid)
            putExtra(BroadcastLogEventUseCase.EXTRA_TID, logLine.tid)
            putExtra(BroadcastLogEventUseCase.EXTRA_DATE_AND_TIME, logLine.dateAndTime)
        }

        runCatching { context.sendBroadcast(intent) }
    }
}
