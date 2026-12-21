package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

interface UpdateSearchModeUseCase {
    suspend operator fun invoke(mode: LogSearchMode)
}
