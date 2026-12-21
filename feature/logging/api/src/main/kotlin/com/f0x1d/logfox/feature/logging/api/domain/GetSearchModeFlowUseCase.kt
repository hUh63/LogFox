package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
import kotlinx.coroutines.flow.Flow

interface GetSearchModeFlowUseCase {
    operator fun invoke(): Flow<LogSearchMode>
}
