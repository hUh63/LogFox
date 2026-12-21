package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.data.LoggingRepository
import com.f0x1d.logfox.feature.logging.api.domain.StartLoggingUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.preferences.api.data.ServiceSettingsRepository
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class StartLoggingUseCaseImpl @Inject constructor(
    private val loggingRepository: LoggingRepository,
    private val serviceSettingsRepository: ServiceSettingsRepository,
) : StartLoggingUseCase {

    override fun invoke(
        terminal: Terminal,
        startingId: Long,
        lastLogTime: Long?,
        pid: Int?,
    ): Flow<LogLine> = loggingRepository.startLogging(
        terminal = terminal,
        startingId = startingId,
        pid = pid,
        // A buffered timestamp can be in the future (clock change, an old line from a device
        // with a skewed clock). `logcat -T <future>` then prints nothing at all until that
        // moment, which looks exactly like "logging stopped after switching backends"
        startLogsTime = lastLogTime
            ?.let { minOf(it + 1, System.currentTimeMillis()) }
            ?: if (serviceSettingsRepository.showLogsFromAppLaunch().value) {
                System.currentTimeMillis()
            } else {
                null
            },
    )
}
