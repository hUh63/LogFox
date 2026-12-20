package com.f0x1d.logfox.feature.preferences.api.domain.ui

import com.f0x1d.logfox.feature.preferences.api.OrientationMode

interface GetOrientationModeUseCase {
    operator fun invoke(): OrientationMode
}
