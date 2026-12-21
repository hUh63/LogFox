package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.UpdateSearchModeUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.feature.logging.impl.data.SearchDataSource
import javax.inject.Inject

internal class UpdateSearchModeUseCaseImpl @Inject constructor(
    private val searchDataSource: SearchDataSource,
) : UpdateSearchModeUseCase {
    override suspend fun invoke(mode: LogSearchMode) {
        searchDataSource.updateSearchMode(mode)
    }
}
