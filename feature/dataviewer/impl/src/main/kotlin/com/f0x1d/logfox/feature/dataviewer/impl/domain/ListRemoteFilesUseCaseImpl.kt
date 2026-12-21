package com.f0x1d.logfox.feature.dataviewer.impl.domain

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.ListRemoteFilesUseCase
import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import javax.inject.Inject

internal class ListRemoteFilesUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : ListRemoteFilesUseCase {

    override suspend fun invoke(packageName: String): Result<RemoteFiles> = runCatching {
        dataViewerRepository.listRemoteFiles(packageName)
    }
}
