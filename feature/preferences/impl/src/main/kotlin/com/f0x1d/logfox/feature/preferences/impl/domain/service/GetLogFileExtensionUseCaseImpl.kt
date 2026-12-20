package com.f0x1d.logfox.feature.preferences.impl.domain.service

import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.data.ServiceSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.service.GetLogFileExtensionUseCase
import javax.inject.Inject

internal class GetLogFileExtensionUseCaseImpl @Inject constructor(
    private val serviceSettingsRepository: ServiceSettingsRepository,
    private val logsSettingsRepository: LogsSettingsRepository,
) : GetLogFileExtensionUseCase {

    override fun invoke(): String = when {
        !logsSettingsRepository.exportLogsGzipped().value &&
            serviceSettingsRepository.exportLogsAsTxt().value -> "txt"

        logsSettingsRepository.exportLogsGzipped().value -> "log.gz"
        else -> "log"
    }
}
