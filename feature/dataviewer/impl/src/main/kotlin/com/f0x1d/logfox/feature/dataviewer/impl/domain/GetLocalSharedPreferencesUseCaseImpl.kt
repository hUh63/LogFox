package com.f0x1d.logfox.feature.dataviewer.impl.domain

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetLocalSharedPreferencesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile
import javax.inject.Inject

internal class GetLocalSharedPreferencesUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : GetLocalSharedPreferencesUseCase {

    override fun invoke(): List<SharedPreferencesFile> = dataViewerRepository.localSharedPreferences()
}
