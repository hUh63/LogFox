package com.f0x1d.logfox.feature.preferences.impl.domain.logs

import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.api.domain.logs.GetKeepScreenOnFlowUseCase
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class GetKeepScreenOnFlowUseCaseImpl @Inject constructor(
    private val logsSettingsRepository: LogsSettingsRepository,
) : GetKeepScreenOnFlowUseCase {

    override fun invoke(): Flow<Boolean> = logsSettingsRepository.keepScreenOn()
}
