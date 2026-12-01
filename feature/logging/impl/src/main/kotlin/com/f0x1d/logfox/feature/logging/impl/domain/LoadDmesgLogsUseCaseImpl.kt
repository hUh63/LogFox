package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.data.DmesgRepository
import com.f0x1d.logfox.feature.logging.api.domain.LoadDmesgLogsUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import javax.inject.Inject

internal class LoadDmesgLogsUseCaseImpl @Inject constructor(
    private val dmesgRepository: DmesgRepository,
) : LoadDmesgLogsUseCase {

    override suspend fun invoke(): List<LogLine> = dmesgRepository.load()
}
