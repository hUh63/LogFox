package com.f0x1d.logfox.feature.preferences.impl.domain.ui

import com.f0x1d.logfox.feature.preferences.api.OrientationMode
import com.f0x1d.logfox.feature.preferences.api.data.UISettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.ui.GetOrientationModeUseCase
import javax.inject.Inject

internal class GetOrientationModeUseCaseImpl @Inject constructor(
    private val uiSettingsRepository: UISettingsRepository,
) : GetOrientationModeUseCase {

    override fun invoke(): OrientationMode = runCatching {
        uiSettingsRepository.orientationMode().value
    }.getOrDefault(OrientationMode.SENSOR)
}
