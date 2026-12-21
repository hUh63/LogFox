package com.f0x1d.logfox.feature.dataviewer.api.domain

interface GetDatabaseTablesUseCase {
    suspend operator fun invoke(databasePath: String): Result<List<String>>
}
