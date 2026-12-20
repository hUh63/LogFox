package com.f0x1d.logfox.feature.preferences.api.domain.ui

import com.f0x1d.logfox.feature.preferences.api.OrientationMode

interface SetOrientationModeUseCase {
    operator fun invoke(mode: OrientationMode)
}
