package com.f0x1d.logfox.feature.dataviewer.impl.domain

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetPreferencesEntriesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import javax.inject.Inject

internal class GetPreferencesEntriesUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : GetPreferencesEntriesUseCase {

    override suspend fun invoke(preferencesPath: String): Result<List<PreferenceEntry>> = runCatching {
        dataViewerRepository.preferenceEntries(preferencesPath)
    }
}
