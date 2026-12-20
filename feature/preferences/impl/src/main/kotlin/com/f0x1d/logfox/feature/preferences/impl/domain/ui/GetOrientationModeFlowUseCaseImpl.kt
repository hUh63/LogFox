package com.f0x1d.logfox.feature.preferences.impl.domain.ui

import com.f0x1d.logfox.feature.preferences.api.OrientationMode
import com.f0x1d.logfox.feature.preferences.api.data.UISettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.ui.GetOrientationModeFlowUseCase
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class GetOrientationModeFlowUseCaseImpl @Inject constructor(
    private val uiSettingsRepository: UISettingsRepository,
) : GetOrientationModeFlowUseCase {

    override fun invoke(): Flow<OrientationMode> = uiSettingsRepository.orientationMode()
}
