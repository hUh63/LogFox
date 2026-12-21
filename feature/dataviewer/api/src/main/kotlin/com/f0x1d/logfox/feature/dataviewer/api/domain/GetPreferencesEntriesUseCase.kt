package com.f0x1d.logfox.feature.dataviewer.api.domain

import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry

interface GetPreferencesEntriesUseCase {
    suspend operator fun invoke(preferencesPath: String): Result<List<PreferenceEntry>>
}
