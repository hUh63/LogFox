package com.f0x1d.logfox.feature.crashes.api.domain

import android.net.Uri
import com.f0x1d.logfox.feature.crashes.api.data.CrashReportFormat

interface ExportCrashReportUseCase {
    suspend operator fun invoke(
        crashId: Long,
        uri: Uri,
        format: CrashReportFormat,
    ): Result<Unit>
}
