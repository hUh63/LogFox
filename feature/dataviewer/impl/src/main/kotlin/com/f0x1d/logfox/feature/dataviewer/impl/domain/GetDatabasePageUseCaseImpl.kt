package com.f0x1d.logfox.feature.dataviewer.impl.domain

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.GetDatabasePageUseCase
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import javax.inject.Inject

internal class GetDatabasePageUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : GetDatabasePageUseCase {

    override suspend fun invoke(
        databasePath: String,
        table: String,
        offset: Int,
        limit: Int,
    ): Result<DatabaseTablePage> = runCatching {
        dataViewerRepository.tablePage(databasePath, table, offset, limit)
    }
}
