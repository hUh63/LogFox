package com.f0x1d.logfox.feature.preferences.api.domain.ui

import com.f0x1d.logfox.feature.preferences.api.OrientationMode
import kotlinx.coroutines.flow.Flow

interface GetOrientationModeFlowUseCase {
    operator fun invoke(): Flow<OrientationMode>
}
