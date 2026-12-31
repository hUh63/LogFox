package com.f0x1d.logfox.feature.preferences.impl.domain.logs

import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetLogsLevelFiltersUseCase
import javax.inject.Inject

internal class GetLogsLevelFiltersUseCaseImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
) : GetLogsLevelFiltersUseCase {

    override fun invoke(): Set<String> {
        val raw = logsSettingsRepository.logsLevelFilters().value.trim()

        // A blank value is what every build up to 1.165 stored for "no level filter": it has
        // always meant every level. An explicit "nothing selected" is stored as NONE_TOKEN by
        // SetLogsLevelFiltersUseCaseImpl, so the two states stay distinguishable.
        if (raw.isEmpty()) return GetLogsLevelFiltersUseCase.ALL_LEVEL_NAMES

        if (raw == GetLogsLevelFiltersUseCase.NONE_TOKEN) return emptySet()

        return raw.split(SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != GetLogsLevelFiltersUseCase.NONE_TOKEN }
            .toSet()
    }

    private companion object {
        const val SEPARATOR = ","
    }
}
