package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.ClearLogsUseCase
import com.f0x1d.logfox.feature.logging.impl.data.LogsPublishCoordinator
import javax.inject.Inject

internal class ClearLogsUseCaseImpl @Inject constructor(
    private val logsPublishCoordinator: LogsPublishCoordinator,
) : ClearLogsUseCase {
    override suspend fun invoke() {
        // Buffer clear and UI reset under the publisher's lock: see LogsPublishCoordinator
        logsPublishCoordinator.clear()
    }
}
