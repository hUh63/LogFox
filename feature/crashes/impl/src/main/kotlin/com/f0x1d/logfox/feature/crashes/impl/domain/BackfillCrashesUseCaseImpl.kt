package com.f0x1d.logfox.feature.crashes.impl.domain

import com.f0x1d.logfox.feature.crashes.api.data.CrashDetectingRepository
import com.f0x1d.logfox.feature.crashes.api.domain.BackfillCrashesUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import javax.inject.Inject

internal class BackfillCrashesUseCaseImpl @Inject constructor(
    private val crashDetectingRepository: CrashDetectingRepository,
) : BackfillCrashesUseCase {

    override suspend fun invoke(lines: List<LogLine>) {
        crashDetectingRepository.backfill(lines)
    }
}
