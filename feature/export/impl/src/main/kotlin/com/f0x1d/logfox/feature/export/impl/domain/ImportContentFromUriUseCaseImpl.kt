package com.f0x1d.logfox.feature.export.impl.domain

import android.net.Uri
import com.f0x1d.logfox.feature.export.api.data.ExportRepository
import com.f0x1d.logfox.feature.export.api.domain.ImportContentFromUriUseCase
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

internal class ImportContentFromUriUseCaseImpl @Inject constructor(
    private val exportRepository: ExportRepository,
) : ImportContentFromUriUseCase {

    override suspend fun invoke(uri: Uri): Result<String?> = try {
        Result.success(exportRepository.readContentFromUri(uri))
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Result.failure(throwable)
    }
}
