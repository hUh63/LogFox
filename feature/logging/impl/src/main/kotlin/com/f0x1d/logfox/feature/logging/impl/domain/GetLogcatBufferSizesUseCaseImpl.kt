package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Parses `logcat -g` through the currently selected terminal.
 *
 * The output looks like:
 * `main: ring buffer is 256 KiB (250 KiB consumed), max entry is 5120 B, max payload is 4068 B`
 * Only the «ring buffer is <n> <unit>» part is read: the consumed/max entry values change with
 * every log line and are not part of the setting.
 */
internal class GetLogcatBufferSizesUseCaseImpl @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : GetLogcatBufferSizesUseCase {

    private companion object {
        const val COMMAND = "logcat"

        const val BYTES_PER_KIB = 1024

        val BUFFER_LINE = Regex("""([A-Za-z0-9_]+):\s+ring buffer is\s+(\d+)\s*(B|KiB|MiB|GiB)""")

        fun toKiB(value: Long, unit: String): Int = when (unit) {
            "GiB" -> (value * 1024 * 1024).toInt()
            "MiB" -> (value * 1024).toInt()
            "KiB" -> value.toInt()
            // A size below 1 KiB has no meaning here, round it up so it stays visible
            else -> ((value + BYTES_PER_KIB - 1) / BYTES_PER_KIB).toInt()
        }
    }

    override suspend fun invoke(): Result<Map<String, Int>> = withContext(ioDispatcher) {
        runCatching {
            val terminal = getSelectedTerminalUseCase()
            val result = terminal.executeNow(COMMAND, "-g")

            // toybox reports usage errors on stderr and some shells still return 0, so both
            // streams are searched instead of trusting the exit code alone
            val text = result.output + "\n" + result.errorOutput

            val sizes = BUFFER_LINE.findAll(text).associate { match ->
                val (name, value, unit) = match.destructured

                name to toKiB(value.toLong(), unit)
            }

            if (sizes.isEmpty()) {
                throw IllegalStateException(
                    result.errorOutput.trim()
                        .ifEmpty { result.output.trim() }
                        .ifEmpty { "logcat -g printed nothing" },
                )
            }

            sizes
        }.onFailure {
            if (it is CancellationException) throw it
            Timber.w(it, "Reading logcat buffer sizes failed")
        }
    }
}
