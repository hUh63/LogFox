package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.data.DmesgRepository
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableException
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableReason
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.impl.dmesg.DmesgParser
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import kotlinx.coroutines.CancellationException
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

        val result = try {
            terminal.executeNow(COMMAND)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "dmesg execution failed")
            throw DmesgUnavailableException(
                DmesgUnavailableReason.OTHER,
                throwable.localizedMessage,
            )
        }

        // Some shells return exit code 0 while printing "Permission denied" into stderr, so the
        // error output is checked as well instead of trusting the exit code alone.
        //
        // Only stderr is inspected: dmesg *content* is full of SELinux "avc: denied" lines, and
        // matching on stdout turned every such device into "you need root" even when the dump
        // had been read successfully.
        val errorText = result.errorOutput.trim()

        // toybox dmesg reports the missing capability as "dmesg: klogctl: Permission denied",
        // which used to be shown verbatim as a warning in the viewer
        if (isPermissionDenied(errorText)) {
            Timber.d("dmesg denied through %s: %s", terminal.type.key, errorText)

            throw DmesgUnavailableException(
                DmesgUnavailableReason.PERMISSION,
                errorText.takeIf { it.isNotEmpty() },
            )
        }

        if (!result.isSuccessful) {
            // A plain app shell cannot read the kernel ring buffer. The failure does not always
            // say "denied" (some toybox builds print "klogctl: EPERM", others print nothing at
            // all), and reporting it as OTHER showed a red "OTHER" banner with no actionable
            // hint - the user had no way to learn that the backend needs root/Shizuku.
            val reason = if (terminal.type == TerminalType.Default) {
                DmesgUnavailableReason.PERMISSION
            } else {
                DmesgUnavailableReason.OTHER
            }

            Timber.d("dmesg failed through %s (%s): %s", terminal.type.key, reason, errorText)

            throw DmesgUnavailableException(reason, errorText.takeIf { it.isNotEmpty() })
        }

        if (result.output.isBlank()) {
            throw DmesgUnavailableException(DmesgUnavailableReason.EMPTY)
        }

        DmesgParser.parse(result.output)
    }

    private fun isPermissionDenied(text: String): Boolean {
        if (text.isEmpty()) return false

        return text.contains("denied", ignoreCase = true) ||
            text.contains("not permitted", ignoreCase = true) ||
            text.contains("klogctl", ignoreCase = true)
    }

    private companion object {
        const val COMMAND = "dmesg"
    }
}
