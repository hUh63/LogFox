package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.domain.SetLogcatBufferSizeUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.abs

/**
 * Resizes logcat's ring buffers with `logcat -b main,system,crash -G <size>K`.
 *
 * `-G` is fire and forget: a rejected value (out of memory for that buffer, a buffer that does
 * not exist on this device, a terminal without shell rights) can return 0 without changing
 * anything. The sizes are therefore read back with [GetLogcatBufferSizesUseCase] and compared.
 */
internal class SetLogcatBufferSizeUseCaseImpl @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    private val getLogcatBufferSizesUseCase: GetLogcatBufferSizesUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : SetLogcatBufferSizeUseCase {

    override suspend fun invoke(buffers: List<String>, sizeKiB: Int): Result<Unit> = withContext(ioDispatcher) {
        if (sizeKiB <= 0) {
            return@withContext Result.failure(IllegalArgumentException("Size must be positive: $sizeKiB KiB"))
        }

        val targets = buffers.map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { SetLogcatBufferSizeUseCase.DEFAULT_BUFFERS }

        runCatching {
            val terminal = getSelectedTerminalUseCase()

            val result = terminal.executeNow("logcat", "-b", targets.joinToString(","), "-G", "${sizeKiB}K")

            if (!result.isSuccessful) throw IllegalStateException(result.readableError())

            val actual = getLogcatBufferSizesUseCase().getOrElse { throwable ->
                throw IllegalStateException(readableMessage(throwable), throwable)
            }

            val mismatched = targets.mapNotNull { name ->
                val size = actual[name] ?: return@mapNotNull "$name: not reported"

                if (abs(size - sizeKiB) <= SetLogcatBufferSizeUseCase.TOLERANCE_KIB) null else "$name: $size KiB"
            }

            if (mismatched.isNotEmpty()) {
                throw IllegalStateException(
                    "${sizeKiB} KiB did not stick (${mismatched.joinToString(", ")})",
                )
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Timber.w(it, "Setting the logcat buffer size to %d KiB failed", sizeKiB)
        }
    }

    private fun TerminalResult.readableError(): String = errorOutput.trim()
        .ifEmpty { output.trim() }
        .ifEmpty { "logcat -G failed with exit code $exitCode" }

    private fun readableMessage(throwable: Throwable): String =
        throwable.message?.takeIf { it.isNotBlank() } ?: throwable.javaClass.simpleName
}
