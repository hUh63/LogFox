package com.f0x1d.logfox.feature.crashes.api.domain

import android.net.Uri
import com.f0x1d.logfox.feature.crashes.api.data.MappingImportResult

interface ImportMappingUseCase {
    suspend operator fun invoke(uri: Uri): MappingImportResult
}
