package com.f0x1d.logfox.feature.dataviewer.api.domain

import java.io.File

interface FetchRemoteFileUseCase {
    suspend operator fun invoke(packageName: String, remotePath: String): Result<File>
}
