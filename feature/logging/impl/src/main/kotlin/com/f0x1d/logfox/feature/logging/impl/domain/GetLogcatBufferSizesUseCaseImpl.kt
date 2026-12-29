package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatBufferSizesUseCase
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferException
import com.f0x1d.logfox.feature.logging.api.exception.LogcatBufferFailure
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.ResolvePrivilegedTerminalUseCase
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
 * every log line and are not part of the setting. Both streams are searched because toybox
 * prints some errors on stderr while still exiting 0.
 */
internal class GetLogcatBufferSizesUseCaseImpl @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    private val resolvePrivilegedTerminalUseCase: ResolvePrivilegedTerminalUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : GetLogcatBufferSizesUseCase {

    private companion object {
        const val COMMAND = "logcat"

        const val BYTES_PER_KIB = 1024

        val BUFFER_LINE = Regex(
            """([A-Za-z0-9_]+):\s+ring buffer is\s+(\d+)\s*(B|KiB|MiB|GiB|KB|MB|GB|K|M|G)\b""",
        )

        fun toKiB(value: Long, unit: String): Int = when (unit) {
            "GiB", "GB", "G" -> (value * 1024 * 1024).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            "MiB", "MB", "M" -> (value * 1024).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            "KiB", "KB", "K" -> value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            // A size below 1 KiB has no meaning here, round it up so it stays visible
            else -> ((value + BYTES_PER_KIB - 1) / BYTES_PER_KIB).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        /** Same textual checks used by the dmesg reader: shells phrase it differently. */
        fun looksLikePermission(text: String): Boolean {
            if (text.isEmpty()) return false

            return text.contains("permission", ignoreCase = true) ||
                text.contains("denied", ignoreCase = true) ||
                text.contains("not permitted", ignoreCase = true) ||
                text.contains("operation not allowed", ignoreCase = true) ||
                text.contains("eperm", ignoreCase = true) ||
                text.contains("eacces", ignoreCase = true) ||
                text.contains("avc: denied", ignoreCase = true)
        }
    }

    override suspend fun invoke(): Result<Map<String, Int>> = withContext(ioDispatcher) {
        runCatching {
            // Auto-grant ladder: Root -> Shizuku -> wireless ADB -> legacy ADB shell. The
            // selected backend is used when it is privileged; otherwise the best available
            // one runs the command, so a device with root/Shizuku never sees a permission hint
            val terminal = resolvePrivilegedTerminalUseCase.resolve(getSelectedTerminalUseCase())
            val result = terminal.executeNow(COMMAND, "-g")

            val text = result.output + "\n" + result.errorOutput

            val sizes = BUFFER_LINE.findAll(text).associate { match ->
                val (name, value, unit) = match.destructured

                name to toKiB(value.toLong(), unit)
            }

            if (sizes.isEmpty()) {
                val detail = result.errorOutput.trim()
                    .ifEmpty { result.output.trim() }
                    .ifEmpty { "logcat -g printed nothing (exit code ${result.exitCode})" }

                val reason = when {
                    looksLikePermission(text) -> LogcatBufferFailure.PERMISSION
                    // The plain app shell has no logd write rights on modern Android: a silent
                    // failure there means the backend has to be switched, not that logcat is broken
                    terminal.type == TerminalType.Default && !result.isSuccessful ->
                        LogcatBufferFailure.PERMISSION
                    terminal.type == TerminalType.Default && result.output.isBlank() ->
                        LogcatBufferFailure.PERMISSION
                    else -> LogcatBufferFailure.OTHER
                }

                throw LogcatBufferException(reason, detail)
            }

            sizes
        }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            Timber.w(throwable, "Reading logcat buffer sizes failed")
        }
    }
}
