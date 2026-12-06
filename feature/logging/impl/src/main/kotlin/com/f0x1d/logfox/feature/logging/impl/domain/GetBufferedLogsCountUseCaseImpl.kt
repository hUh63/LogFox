package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.domain.GetBufferedLogsCountUseCase
import com.f0x1d.logfox.feature.logging.impl.data.LogsBufferDataSource
import javax.inject.Inject

internal class GetBufferedLogsCountUseCaseImpl @Inject constructor(
    private val logsBufferDataSource: LogsBufferDataSource,
) : GetBufferedLogsCountUseCase {
    override suspend fun invoke(): Int = logsBufferDataSource.size()
}
