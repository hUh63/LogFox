package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.PublishLogsUseCase
import com.f0x1d.logfox.feature.logging.impl.data.LogsPublishCoordinator
import javax.inject.Inject

internal class PublishLogsUseCaseImpl @Inject constructor(
    private val logsPublishCoordinator: LogsPublishCoordinator,
) : PublishLogsUseCase {
    override suspend operator fun invoke() {
        logsPublishCoordinator.publishIfChanged()
    }
}
