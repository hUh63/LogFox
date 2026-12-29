package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.data.DmesgRepository
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableException
import com.f0x1d.logfox.feature.logging.api.exception.DmesgUnavailableReason
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.impl.dmesg.DmesgParser
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.domain.ResolvePrivilegedTerminalUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Reads the kernel ring buffer, walking the privilege ladder until one backend can actually
 * read it.
 *
 * On Android 10+ the kernel refuses `/dev/kmsg` / `klogctl` to the shell uid (2000) through
 * SELinux. That uid is also what Shizuku and wireless ADB run as, so a device with Shizuku
 * "granted" still cannot read dmesg - and the previous code reported that as an "OTHER" failure
 * whose hint only said "needs root or Shizuku", which looked like the permission had not been
 * detected. The ladder now really tries Root, Shizuku, wireless ADB and the plain shell (legacy
 * ADB after `adb shell pm grant ... READ_LOGS`) in that order, and remembers *why* each one
 * failed so the UI can tell the truth: [DmesgUnavailableReason.SHELL_RESTRICTED] when only
 * shell-based backends were available and SELinux refused them (root is the only way), or
 * [DmesgUnavailableReason.PERMISSION] when root itself was refused.
 */
internal class DmesgRepositoryImpl @Inject constructor(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
    private val resolvePrivilegedTerminalUseCase: ResolvePrivilegedTerminalUseCase,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : DmesgRepository {

    override suspend fun load(): List<LogLine> = withContext(ioDispatcher) {
        val selected = try {
            getSelectedTerminalUseCase()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "selected terminal unavailable for dmesg")
            null
        }

        val ordered = ArrayList<Terminal>(4)
        val seen = HashSet<TerminalType>()

        fun add(terminal: Terminal?) {
            if (terminal != null && seen.add(terminal.type)) ordered.add(terminal)
        }

        add(selected)
        for (terminal in resolvePrivilegedTerminalUseCase.ladder()) add(terminal)

        var permissionError: String? = null
        var rootAttempted = false
        var rootFailure: String? = null
        var empty = false
        var otherError: String? = null

        for (terminal in ordered) {
            if (terminal.type == TerminalType.Root) rootAttempted = true

            val result = try {
                terminal.executeNow(COMMAND)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.w(throwable, "dmesg execution failed through %s", terminal.type.key)
                if (terminal.type == TerminalType.Root) {
                    rootFailure = throwable.localizedMessage ?: "execution failed"
                } else {
                    otherError = throwable.localizedMessage ?: otherError
                }
                continue
            }

            // Some shells return exit code 0 while printing "Permission denied" into stderr, so
            // the error output is checked as well instead of trusting the exit code alone. Only
            // stderr is inspected: dmesg *content* is full of SELinux "avc: denied" lines.
            val errorText = result.errorOutput.trim()

            if (isPermissionDenied(errorText)) {
                Timber.d("dmesg denied through %s: %s", terminal.type.key, errorText)
                if (terminal.type == TerminalType.Root) {
                    rootFailure = errorText.ifEmpty { "permission denied" }
                } else {
                    permissionError = errorText.ifEmpty { permissionError ?: "" }
                }
                continue
            }

            if (!result.isSuccessful) {
                // Shell-based backends all run as uid 2000, which SELinux refuses klogctl on
                // Android 10+ whatever the app itself was granted: that is a permission failure,
                // not a generic error. A root failure stays "OTHER"/"PERMISSION" with its detail.
                val detail = errorText.ifEmpty { "exit code ${result.exitCode}" }
                if (terminal.type == TerminalType.Root) {
                    rootFailure = detail
                } else {
                    permissionError = detail
                }
                continue
            }

            if (result.output.isBlank()) {
                empty = true
                continue
            }

            return@withContext DmesgParser.parse(result.output)
        }

        when {
            permissionError != null -> throw DmesgUnavailableException(
                if (rootAttempted) DmesgUnavailableReason.PERMISSION else DmesgUnavailableReason.SHELL_RESTRICTED,
                permissionError?.takeIf { it.isNotEmpty() },
            )

            empty -> throw DmesgUnavailableException(DmesgUnavailableReason.EMPTY)

            else -> throw DmesgUnavailableException(
                if (rootAttempted) DmesgUnavailableReason.PERMISSION else DmesgUnavailableReason.OTHER,
                rootFailure ?: otherError,
            )
        }
    }

    private fun isPermissionDenied(text: String): Boolean {
        if (text.isEmpty()) return false

        return text.contains("denied", ignoreCase = true) ||
            text.contains("not permitted", ignoreCase = true) ||
            text.contains("operation not allowed", ignoreCase = true) ||
            text.contains("eperm", ignoreCase = true) ||
            text.contains("eacces", ignoreCase = true) ||
            text.contains("klogctl", ignoreCase = true)
    }

    private companion object {
        const val COMMAND = "dmesg"
    }
}
