package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.GetLogsAppendedTotalUseCase
import com.f0x1d.logfox.feature.logging.impl.data.LogsBufferDataSource
import javax.inject.Inject

internal class GetLogsAppendedTotalUseCaseImpl @Inject constructor(
    private val logsBufferDataSource: LogsBufferDataSource,
) : GetLogsAppendedTotalUseCase {
    override suspend fun invoke(): Long = logsBufferDataSource.appendedTotal()
}
