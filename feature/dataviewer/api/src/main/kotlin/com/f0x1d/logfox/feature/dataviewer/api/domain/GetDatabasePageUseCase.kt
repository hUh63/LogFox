package com.f0x1d.logfox.feature.dataviewer.api.domain

import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage

interface GetDatabasePageUseCase {
    suspend operator fun invoke(
        databasePath: String,
        table: String,
        offset: Int,
        limit: Int,
    ): Result<DatabaseTablePage>
}
