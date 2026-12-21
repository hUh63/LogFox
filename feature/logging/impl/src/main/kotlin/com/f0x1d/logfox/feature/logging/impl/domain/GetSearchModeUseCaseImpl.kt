package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.GetSearchModeUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import com.f0x1d.logfox.feature.logging.impl.data.SearchDataSource
import javax.inject.Inject

internal class GetSearchModeUseCaseImpl @Inject constructor(
    private val searchDataSource: SearchDataSource,
) : GetSearchModeUseCase {
    override fun invoke(): LogSearchMode = searchDataSource.searchMode.value
}
