package com.f0x1d.logfox.feature.dataviewer.api.domain

import android.net.Uri

interface ExportDatabaseUseCase {
    suspend operator fun invoke(databasePath: String, uri: Uri): Result<Unit>
}
