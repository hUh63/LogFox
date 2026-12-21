package com.f0x1d.logfox.feature.dataviewer.api.domain

import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles

interface ListRemoteFilesUseCase {
    suspend operator fun invoke(packageName: String): Result<RemoteFiles>
}
