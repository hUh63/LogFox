package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeFlowUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.feature.logging.impl.data.SearchDataSource
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class GetSearchModeFlowUseCaseImpl @Inject constructor(
    private val searchDataSource: SearchDataSource,
) : GetSearchModeFlowUseCase {
    override fun invoke(): Flow<LogSearchMode> = searchDataSource.searchMode
}
