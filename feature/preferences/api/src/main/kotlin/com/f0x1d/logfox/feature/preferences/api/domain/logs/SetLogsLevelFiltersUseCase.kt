package com.f0x1d.logfox.feature.preferences.api.domain.logs

/** Persists the selected level chips (values are level names). */
interface SetLogsLevelFiltersUseCase {
    operator fun invoke(levels: Set<String>)
}
