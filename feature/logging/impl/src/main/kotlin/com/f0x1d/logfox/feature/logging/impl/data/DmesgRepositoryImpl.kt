package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.data.DmesgRepository
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableException
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.impl.dmesg.DmesgParser
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Reads the kernel ring buffer through the currently selected terminal.
 *
 * The plain (non-root) shell cannot read `dmesg` on modern Android - the caller gets a
 * [DmesgUnavailableException] carrying the shell's own message so the UI can explain what to do.
 */
internal class DmesgRepositoryImpl @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : DmesgRepository {

    override suspend fun load(): List<LogLine> = withContext(ioDispatcher) {
        val terminal = getSelectedTerminalUseCase()

        val result = runCatching { terminal.executeNow(COMMAND) }
            .getOrElse { throwable ->
                Timber.w(throwable, "dmesg execution failed")
                throw DmesgUnavailableException(throwable.localizedMessage)
            }

        // Some shells return exit code 0 while printing "Permission denied" into stderr, so the
        // error output is checked as well instead of trusting the exit code alone.
        //
        // Only stderr is inspected: dmesg *content* is full of SELinux "avc: denied" lines, and
        // matching on stdout turned every such device into "you need root" even when the dump
        // had been read successfully.
        val errorText = result.errorOutput.trim()
        val denied = errorText.contains("denied", ignoreCase = true)

        if (denied || !result.isSuccessful) {
            throw DmesgUnavailableException(errorText.takeIf { it.isNotEmpty() } ?: DENIED_MESSAGE)
        }

        if (result.output.isBlank()) {
            throw DmesgUnavailableException(EMPTY_MESSAGE)
        }

        DmesgParser.parse(result.output)
    }

    private companion object {
        const val COMMAND = "dmesg"
        const val DENIED_MESSAGE = "Permission denied: kernel logs require root or Shizuku"
        const val EMPTY_MESSAGE = "dmesg returned no output"
    }
}
