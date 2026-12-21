package com.f0x1d.logfox.feature.dataviewer.api.domain

import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile

interface GetLocalDatabasesUseCase {
    operator fun invoke(): List<DatabaseFile>
}
