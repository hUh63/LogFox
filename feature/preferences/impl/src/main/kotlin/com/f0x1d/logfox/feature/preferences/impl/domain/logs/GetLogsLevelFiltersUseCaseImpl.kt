package com.f0x1d.logfox.feature.preferences.impl.domain.logs

import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsLevelFiltersUseCase
import javax.inject.Inject

internal class GetLogsLevelFiltersUseCaseImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
) : GetLogsLevelFiltersUseCase {
    override fun invoke(): Set<String> = logsSettingsRepository.logsLevelFilters().value
        .split(SEPARATOR)
        .filter { it.isNotEmpty() }
        .toSet()

    private companion object {
        const val SEPARATOR = ","
    }
}
