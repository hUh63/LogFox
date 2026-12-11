package com.f0x1d.logfox.feature.preferences.impl.domain.logs

import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.logs.SetLogsLevelFiltersUseCase
import javax.inject.Inject

internal class SetLogsLevelFiltersUseCaseImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
) : SetLogsLevelFiltersUseCase {
    override fun invoke(levels: Set<String>) {
        // Sorted so the stored value is stable (and readable when debugging)
        logsSettingsRepository.logsLevelFilters().set(levels.sorted().joinToString(","))
    }
}
