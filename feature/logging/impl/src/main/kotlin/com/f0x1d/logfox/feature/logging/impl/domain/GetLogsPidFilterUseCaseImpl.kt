package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsPidFilterUseCase
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import javax.inject.Inject

internal class GetLogsPidFilterUseCaseImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
) : GetLogsPidFilterUseCase {

    override fun invoke(): Int? = logsSettingsRepository.logsPidFilter().value
        // Anything that is not a positive whole number ("", "  ", "abc", "0", "-1") means
        // "no filter" instead of an error the user would never see
        .trim()
        .toIntOrNull()
        ?.takeIf { it > 0 }
}
