package com.f0x1d.logfox.feature.crashes.impl.domain

import android.net.Uri
import com.f0x1d.logfox.feature.crashes.api.data.CrashExportRepository
import com.f0x1d.logfox.feature.crashes.api.data.CrashReportFormat
import com.f0x1d.logfox.feature.crashes.api.domain.ExportCrashReportUseCase
import javax.inject.Inject

internal class ExportCrashReportUseCaseImpl @Inject constructor(
    private val crashExportRepository: CrashExportRepository,
) : ExportCrashReportUseCase {

    override suspend fun invoke(
        crashId: Long,
        uri: Uri,
        format: CrashReportFormat,
    ): Result<Unit> = runCatching {
        crashExportRepository.exportReport(crashId, uri, format)
    }
}
