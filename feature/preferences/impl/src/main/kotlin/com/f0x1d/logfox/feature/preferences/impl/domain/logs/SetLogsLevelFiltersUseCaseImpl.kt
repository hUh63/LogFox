package com.f0x1d.logfox.feature.preferences.impl.domain.logs

import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsLevelFiltersUseCase
import com.f0x1d.logfox.feature.preferences.api.domain.logs.SetLogsLevelFiltersUseCase
import javax.inject.Inject

internal class SetLogsLevelFiltersUseCaseImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
) : SetLogsLevelFiltersUseCase {
    override fun invoke(levels: Set<String>) {
        // An empty selection needs its own stored marker: a blank value means "every level"
        // (the default and what older builds wrote for an unfiltered list)
        val value = if (levels.isEmpty()) {
            GetLogsLevelFiltersUseCase.NONE_TOKEN
        } else {
            // Sorted so the stored value is stable (and readable when debugging)
            levels.sorted().joinToString(",")
        }

        logsSettingsRepository.logsLevelFilters().set(value)
    }
}
