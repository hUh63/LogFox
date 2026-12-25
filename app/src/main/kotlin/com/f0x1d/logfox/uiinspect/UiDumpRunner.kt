package com.f0x1d.logfox.uiinspect

import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.UUID

/**
 * Dumps the current screen through the terminal the user already picked (Root / Shizuku / ADB)
 * and parses the `uiautomator` XML into a [UiSnapshot].
 *
 * No accessibility service and no new permission: everything goes through
 * [Terminal.executeNow], exactly like the log collection does.
 *
 * Two things make this less trivial than one shell command:
 *
 * - `uiautomator` can only run once at a time (the second instance fails with "could not get
 *   idle state"), so [dump] is serialised by a [Mutex].
 * - the Shizuku backend caps one binder call at ~5 s in its user service, and `uiautomator dump`
 *   on a busy screen takes 1-3 s. The call is therefore wrapped in [withTimeoutOrNull] and a
 *   timeout / empty answer is retried once.
 */
class UiDumpRunner(
    private val getSelectedTerminalUseCase: GetSelectedTerminalUseCase,
) {

    /** Why a dump failed - the caller maps it to a localized message. */
    enum class Failure {
        /** The `Default` terminal is a plain app process: it can not run `uiautomator`. */
        DefaultTerminal,

        /** The terminal is unusable, `uiautomator` is missing, or the shell was not granted. */
        Unavailable,

        /** `ERROR: could not get idle state` - the screen never stopped moving. */
        IdleState,

        /** `ERROR: null root node` - no foreground window (locked screen, ...). */
        NoRootNode,

        /** The dump did not finish in time. */
        Timeout,

        /** Anything else; [Error.message] carries what the terminal printed. */
        Failed,
    }

    sealed interface Result {
        data class Success(val snapshot: UiSnapshot) : Result

        /**
         * @param message a short english diagnostic (exit code + what the terminal printed).
         *   It is what the `ui_dump` MCP tool reports, and the detail line the activity shows
         *   under its localized explanation.
         */
        data class Error(val failure: Failure, val message: String) : Result
    }

    private companion object {
        /** Hard cap for one `executeNow`, longer than the Shizuku binder call but not forever. */
        const val TIMEOUT_MS: Long = 10_000

        /** Probing a terminal must not add another 10 s to a failing dump. */
        const val SUPPORT_TIMEOUT_MS: Long = 3_000

        const val EXIT_FAILED: Int = -1

        /**
         * One dump at a time per process: `uiautomator` can only run one instance, and the
         * mutex used to live on the instance - `UiInspectActivity` and the `ui_dump` MCP tool
         * each built their own runner, so the two could dump at the same time and one of them
         * failed with "could not get idle state" (or read the other one's file).
         */
        val DUMP_LOCK: Mutex = Mutex()

        /** `/data/local/tmp` is written by the shell uid and readable by everyone: keep it short. */
        const val TMP_PREFIX: String = "/data/local/tmp/logfox_ui_"

        const val MAX_MESSAGE_CHARS: Int = 400

        /** Roughly the biggest hierarchy that still fits one binder transaction as UTF-16. */
        const val MAX_XML_BYTES: Int = 200_000

        const val TOO_LARGE_MARK: String = "logfox_ui_too_large"

        /**
         * One `sh -c`, so both backends are happy:
         * - `Runtime.exec(argv)` (Default + Shizuku) and libsu (Root) take the args as an array,
         *   so the script never gets re-tokenised on whitespace,
         * - `uiautomator dump` writes its (error) output on stdout, which the old
         *   `>/dev/null 2>&1 && cat` threw away - that left the user with an empty error for
         *   every failure. It goes into a file that is read back before the XML,
         * - the previous dump and log are removed first so a leftover file from a killed run is
         *   never mistaken for a fresh dump,
         * - a hierarchy bigger than [MAX_XML_BYTES] is not sent back at all: the answer crosses a
         *   binder transaction (Shizuku), whose ~1 MB cap would kill the user service and turn a
         *   too-big screen into "the terminal returned nothing".
         */
        fun script(suffix: String): String =
            "F=${TMP_PREFIX}$suffix.xml; L=${TMP_PREFIX}$suffix.log; " +
                "rm -f \$F \$L; uiautomator dump \$F >\$L 2>&1; " +
                "cat \$L 2>/dev/null; echo; S=\$(cat \$F 2>/dev/null | wc -c); " +
                "if [ \"\${S:-0}\" -gt $MAX_XML_BYTES ]; then echo \"$TOO_LARGE_MARK \$S\"; " +
                "else cat \$F 2>/dev/null; fi; rm -f \$F \$L"

        /**
         * A fresh, unguessable file name per attempt. The fixed `logfox_ui.xml` was predictable:
         * another app (the directory is world writable) could leave a symlink there and the dump
         * - which runs as the shell uid - would have written the hierarchy into it.
         */
        fun dumpSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(12)
    }

    private val WHITESPACE: Regex = Regex("\\s+")

    /**
     * @param interactive true for an explicit user action: uses [Terminal.ensureAccess] so
     *   Root / Shizuku may show its authorization prompt. Background and MCP callers leave it
     *   false and stay silent via [Terminal.isSupported].
     * @return the parsed dump, or a [Result.Error] describing why there is none. Never throws:
     *   a broken terminal / a dying binder comes back as a readable message, but cancellation
     *   and timeouts affecting the caller are always rethrown.
     */
    suspend fun dump(interactive: Boolean = false): Result = DUMP_LOCK.withLock { dumpLocked(interactive) }

    private suspend fun dumpLocked(interactive: Boolean): Result {
        val terminal: Terminal = try {
            getSelectedTerminalUseCase.invoke()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "could not resolve the selected terminal")
            null
        } ?: return Result.Error(Failure.Unavailable, "No terminal is selected")

        if (terminal.type == TerminalType.Default) {
            return Result.Error(
                Failure.DefaultTerminal,
                "The selected terminal is '${TerminalType.Default.key}': uiautomator needs a " +
                    "Root, Shizuku or ADB shell",
            )
        }

        val supported = withTimeoutOrNull(SUPPORT_TIMEOUT_MS) {
            try {
                if (interactive) terminal.ensureAccess() else terminal.isSupported()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                false
            }
        } ?: false

        if (!supported) {
            return Result.Error(
                Failure.Unavailable,
                "The selected terminal ('${terminal.type.key}') is not available",
            )
        }

        val first = attempt(terminal)
        if (!first.retryable) return first.result

        Timber.w("uiautomator dump failed (%s), retrying once", first.result)

        return attempt(terminal).result
    }

    /** Wraps a [Result] with whether a second try could plausibly succeed. */
    private class Attempt(val result: Result, val retryable: Boolean)

    private suspend fun attempt(terminal: Terminal): Attempt {
        val executed: TerminalResult? = withTimeoutOrNull(TIMEOUT_MS) {
            try {
                terminal.executeNow("sh", "-c", script(dumpSuffix()))
            } catch (cancellation: CancellationException) {
                // A cancelled caller must stay cancelled - swallowing it here would keep the
                // activity's coroutine alive after it was cancelled
                throw cancellation
            } catch (throwable: Throwable) {
                TerminalResult(
                    exitCode = EXIT_FAILED,
                    errorOutput = throwable.message ?: throwable.javaClass.simpleName,
                )
            }
        }

        if (executed == null) {
            return Attempt(
                Result.Error(Failure.Timeout, "uiautomator did not finish within ${TIMEOUT_MS / 1000} s"),
                retryable = true,
            )
        }

        val output = executed.output
        val xmlStart = output.indexOf("<?xml")

        if (xmlStart >= 0) {
            val snapshot = UiHierarchyParser.parse(output.substring(xmlStart))

            if (snapshot == null) {
                return Attempt(
                    Result.Error(
                        Failure.Failed,
                        "uiautomator returned ${output.length - xmlStart} chars that are not a hierarchy",
                    ),
                    retryable = false,
                )
            }

            if (snapshot.isEmpty) {
                return Attempt(
                    Result.Error(Failure.NoRootNode, "uiautomator returned an empty hierarchy"),
                    retryable = true,
                )
            }

            return Attempt(Result.Success(snapshot), retryable = false)
        }

        // No XML at all: everything the terminal said is the explanation
        val diagnostic = buildString {
            append(output)
            append(' ')
            append(executed.errorOutput)
        }.trim().replace(WHITESPACE, " ").take(MAX_MESSAGE_CHARS)

        if (diagnostic.contains(TOO_LARGE_MARK)) {
            val bytes = diagnostic.substringAfter(TOO_LARGE_MARK).trim()

            return Attempt(
                Result.Error(
                    Failure.Failed,
                    "the hierarchy is $bytes bytes, more than the $MAX_XML_BYTES bytes that fit " +
                        "one terminal call",
                ),
                retryable = false,
            )
        }

        val failure = classify(diagnostic, executed.exitCode)

        val message = buildString {
            append(diagnostic.ifEmpty { "the terminal returned no output" })
            if (executed.exitCode != 0) append(" [exit ${executed.exitCode}]")
        }

        return Attempt(
            Result.Error(failure, message),
            retryable = failure == Failure.Timeout || diagnostic.isEmpty(),
        )
    }

    /**
     * The three failures `uiautomator` itself reports, plus what a broken terminal looks like:
     *
     * - `ERROR: could not get idle state.` the window hierarchy keeps changing (animation,
     *   video, a FLAG_SECURE surface) and it gave up
     * - `ERROR: null root node returned by UiTestAutomationBridge.` nothing to dump: the screen
     *   is off/locked, or no window has focus
     * - `sh: uiautomator: not found` / exit 127 / permission denied: the backend can not reach
     *   the `uiautomator` binary (or the `su` grant is missing)
     */
    private fun classify(diagnostic: String, exitCode: Int): Failure = when {
        diagnostic.contains("could not get idle state", ignoreCase = true) -> Failure.IdleState

        diagnostic.contains("null root node", ignoreCase = true) -> Failure.NoRootNode

        exitCode == 127 ||
            diagnostic.contains("not found", ignoreCase = true) ||
            diagnostic.contains("permission denied", ignoreCase = true) ||
            diagnostic.contains("not granted", ignoreCase = true) ||
            diagnostic.contains("inaccessible", ignoreCase = true) -> Failure.Unavailable

        diagnostic.contains("timed out", ignoreCase = true) ||
            diagnostic.contains("timeout", ignoreCase = true) -> Failure.Timeout

        else -> Failure.Failed
    }
}
