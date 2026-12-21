package com.f0x1d.logfox.feature.dataviewer.impl.domain

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetDatabaseTablesUseCase
import javax.inject.Inject

internal class GetDatabaseTablesUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : GetDatabaseTablesUseCase {

    override suspend fun invoke(databasePath: String): Result<List<String>> = runCatching {
        dataViewerRepository.tables(databasePath)
    }
}
