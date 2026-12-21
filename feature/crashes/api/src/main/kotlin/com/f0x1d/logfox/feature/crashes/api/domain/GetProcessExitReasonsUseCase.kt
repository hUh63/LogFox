package com.f0x1d.logfox.feature.crashes.api.domain

import com.f0x1d.logfox.feature.crashes.api.model.ProcessExitInfo

interface GetProcessExitReasonsUseCase {
    /**
     * System recorded exit reasons of [packageName], newest first, at most a few entries.
     * Returns an empty list when the platform has no such history (API < 30) or when the
     * system refuses to share it for that package: never throws.
     */
    suspend operator fun invoke(packageName: String): List<ProcessExitInfo>
}
