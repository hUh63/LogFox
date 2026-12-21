package com.f0x1d.logfox.feature.dataviewer.impl.domain

import com.f0x1d.logfox.feature.dataviewer.api.data.DataViewerRepository
import com.f0x1d.logfox.feature.dataviewer.api.domain.FetchRemoteFileUseCase
import java.io.File
import javax.inject.Inject

internal class FetchRemoteFileUseCaseImpl @Inject constructor(
    private val dataViewerRepository: DataViewerRepository,
) : FetchRemoteFileUseCase {

    override suspend fun invoke(packageName: String, remotePath: String): Result<File> = runCatching {
        dataViewerRepository.fetchRemoteFile(packageName, remotePath)
    }
}
