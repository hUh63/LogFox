package com.f0x1d.logfox.feature.dataviewer.impl.domain

import android.net.Uri
import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.ExportDatabaseUseCase
import javax.inject.Inject

internal class ExportDatabaseUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : ExportDatabaseUseCase {

    override suspend fun invoke(databasePath: String, uri: Uri): Result<Unit> = runCatching {
        dataViewerRepository.exportDatabase(databasePath, uri)
    }
}
