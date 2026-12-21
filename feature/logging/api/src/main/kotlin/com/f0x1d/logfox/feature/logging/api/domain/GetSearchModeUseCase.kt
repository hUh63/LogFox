package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

interface GetSearchModeUseCase {
    operator fun invoke(): LogSearchMode
}
