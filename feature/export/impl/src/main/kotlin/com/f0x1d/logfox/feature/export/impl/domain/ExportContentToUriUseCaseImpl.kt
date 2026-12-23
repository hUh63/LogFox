package com.f0x1d.logfox.feature.export.impl.domain

import android.net.Uri
import com.f0x1d.logfox.feature.export.api.data.ExportRepository
import com.f0x1d.logfox.feature.export.api.domain.ExportContentToUriUseCase
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

internal class ExportContentToUriUseCaseImpl @Inject constructor(
    private val exportRepository: ExportRepository,
) : ExportContentToUriUseCase {

    override suspend fun invoke(uri: Uri, content: String): Result<Unit> = try {
        exportRepository.writeContentToUri(uri, content)
        Result.success(Unit)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Result.failure(throwable)
    }
}
