package com.f0x1d.logfox.feature.crashes.api.data

import android.net.Uri

enum class CrashReportFormat(val extension: String) {
    MARKDOWN("md"),
    JSON("json"),
    PLAIN("txt"),
    ;

    companion object {
        fun fromKey(key: String?): CrashReportFormat = entries.firstOrNull {
            it.extension.equals(key, ignoreCase = true) || it.name.equals(key, ignoreCase = true)
        } ?: MARKDOWN
    }
}

interface CrashExportRepository {
    suspend fun exportToFile(crashId: Long, uri: Uri)
    suspend fun exportToZip(crashId: Long, uri: Uri)

    /**
     * Exports the CrashLens-style diagnosis report (Markdown / JSON / plain text) with a
     * device snapshot and personal data masked out.
     */
    suspend fun exportReport(crashId: Long, uri: Uri, format: CrashReportFormat)
}
