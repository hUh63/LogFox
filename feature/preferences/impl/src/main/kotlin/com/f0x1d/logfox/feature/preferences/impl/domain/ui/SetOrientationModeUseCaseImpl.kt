package com.f0x1d.logfox.feature.preferences.impl.domain.ui

import com.f0x1d.logfox.feature.preferences.api.OrientationMode
import com.f0x1d.logfox.feature.preferences.api.data.UISettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.ui.SetOrientationModeUseCase
import javax.inject.Inject

internal class SetOrientationModeUseCaseImpl @Inject constructor(
    private val uiSettingsRepository: UISettingsRepository,
) : SetOrientationModeUseCase {

    override fun invoke(mode: OrientationMode) {
        uiSettingsRepository.orientationMode().set(mode)
    }
}
