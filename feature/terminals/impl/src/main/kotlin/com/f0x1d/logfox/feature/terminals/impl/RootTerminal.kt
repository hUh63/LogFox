package com.f0x1d.logfox.feature.terminals.impl

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class RootTerminal @Inject constructor(
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : Terminal {

    override val type = TerminalType.Root
    override val title = R.string.root

    /**
     * Never blocks on the `su` prompt.
     *
     * `Shell.getShell()` waits for the user to answer the root dialog, and with libsu's
     * default timeout that wait is unbounded. The logging service probes this on every start,
     * so a device where the prompt was never answered left the log list empty forever with no
     * explanation. The non-blocking check answers the common cases immediately; the blocking
     * one only runs behind a deadline.
     */
    override suspend fun isSupported(): Boolean = withContext(ioDispatcher) { probeGranted() }

    /**
     * Only an already-granted root counts here: the blocking `su` probe belongs to [isSupported],
     * and the optional survival-sink probe must never sit in front of the live log collection.
     */
    override suspend fun isAvailableWithoutAsking(): Boolean =
        runCatching { Shell.isAppGrantedRoot() == true }.getOrDefault(false)

    /**
     * When the last probe ended without root (elapsedRealtime, 0 = never failed).
     *
     * On a device that has a root manager but has not granted LogFox, `Shell.isAppGrantedRoot()`
     * is unknown and the only way to learn the answer is to open `su`, which blocks until it is
     * answered or the probe deadline passes. The logging service probes this before every
     * logcat start; without a cache every launch and every restart of the collection sat in
     * that probe for the full timeout before the first line could arrive (the "waiting for
     * logs" screen on start-up / return from background). A negative result is remembered for
     * [UNAVAILABLE_CACHE_MS]; [ensureAccess] and a positive answer clear it immediately, so
     * granting root in the app is never delayed by the cache.
     */
    @Volatile
    private var unavailableSince = 0L

    private fun probeGranted(): Boolean {
        // The call itself throws before the shell singleton exists on some libsu paths
        when (runCatching { Shell.isAppGrantedRoot() }.getOrNull()) {
            true -> {
                unavailableSince = 0L
                return true
            }
            false -> return false
            null -> Unit
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val failedAt = unavailableSince
        if (failedAt != 0L && now - failedAt < UNAVAILABLE_CACHE_MS) return false

        val granted = runWithDeadline(probeGate, probeThread, ROOT_PROBE_TIMEOUT_MS, false) {
            runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        }

        unavailableSince = if (granted) 0L else android.os.SystemClock.elapsedRealtime()

        return granted
    }

    /**
     * Interactive variant: asks the root manager for access.
     *
     * `isSupported()` deliberately never opens the `su` prompt (the logging start-up probes it
     * on every launch). Picking the root backend is an explicit user action though, so it has
     * to show the prompt - before this, picking Root without a grant checked
     * [Shell.isAppGrantedRoot] (which is simply false) and reported "unavailable" without ever
     * asking, and every later attempt did the same.
     */
    override suspend fun ensureAccess(): Boolean = withContext(ioDispatcher) {
        // An explicit request always probes for real: the negative cache only shortens the
        // background start-up probe
        unavailableSince = 0L

        when (runCatching { Shell.isAppGrantedRoot() }.getOrNull()) {
            true -> return@withContext true
            else -> Unit
        }

        val granted = runWithDeadline(probeGate, probeThread, ROOT_ACCESS_TIMEOUT_MS, false) {
            runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        }

        if (!granted) unavailableSince = android.os.SystemClock.elapsedRealtime()

        granted
    }

    /**
     * A stuck `su` prompt (or a command that never returns) parks its thread forever, so the
     * pools are bounded and at most one probe may be in flight at a time.
     *
     * `newCachedThreadPool` had no bound at all: a stuck thread never became idle again, so
     * each probe timeout forked yet another thread - and the logging start-up probes this
     * repeatedly, so an unanswered root prompt leaked a thread per probe.
     */
    private val probeGate = java.util.concurrent.Semaphore(1)

    private val probeThread = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "root-probe").apply { isDaemon = true }
    }

    private val execGate = java.util.concurrent.Semaphore(ROOT_EXEC_THREADS)

    private val execThreads = java.util.concurrent.Executors.newFixedThreadPool(ROOT_EXEC_THREADS) { runnable ->
        Thread(runnable, "root-exec").apply { isDaemon = true }
    }

    /**
     * Runs [block] on [executor] behind [timeoutMs]. The task still occupies its thread after a
     * timeout (su/libsu cannot be interrupted), but it must not keep the gate permit forever:
     * leaking one permit per stuck command permanently disabled the root backend for the rest of
     * the process after ROOT_EXEC_THREADS stalls. The permit is therefore returned at the
     * deadline; the lambda body and the timeout path release it at most once (CAS below).
     */
    private fun <T> runWithDeadline(
        gate: java.util.concurrent.Semaphore,
        executor: java.util.concurrent.ExecutorService,
        timeoutMs: Long,
        fallback: T,
        block: () -> T,
    ): T {
        if (!gate.tryAcquire()) return fallback

        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val releaseOnce = {
            if (active.compareAndSet(true, false)) gate.release()
        }

        val future = try {
            executor.submit(
                java.util.concurrent.Callable {
                    try {
                        block()
                    } finally {
                        releaseOnce()
                    }
                },
            )
        } catch (throwable: Throwable) {
            releaseOnce()

            return fallback
        }

        return try {
            future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (timeout: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            releaseOnce()

            fallback
        } catch (throwable: Throwable) {
            fallback
        }
    }

    override suspend fun executeNow(vararg command: String): TerminalResult = withContext(ioDispatcher) {
        // Shell.cmd().exec() opens a su prompt through getShell() with no timeout: a plain
        // command path (dmesg, the survival sink) must never park an IO thread on an unanswered
        // dialog. Only an already-granted shell may run; asking is ensureAccess()'s job.
        val granted = probeGranted()

        if (!granted) {
            return@withContext TerminalResult(
                exitCode = -1,
                errorOutput = "root access is not granted",
            )
        }

        // libsu's exec() blocks until the command ends; behind runWithDeadline a hung shell
        // command can no longer park the caller's IO thread for good
        val executed = runWithDeadline<Shell.Result?>(
            execGate,
            execThreads,
            ROOT_EXECUTE_TIMEOUT_MS,
            null,
        ) {
            Shell.cmd(command.joinToString(" ") { it.shellQuote() }).exec()
        }

        val result = executed ?: return@withContext TerminalResult(
            exitCode = -1,
            errorOutput = "root command timed out or too many root commands are in flight",
        )

        result.run {
            TerminalResult(
                exitCode = code,
                output = out.joinToString("\n"),
                errorOutput = err.joinToString("\n"),
            )
        }
    }

    // It seems not all devices support "su -c ...".
    // I got feedback that LogFox does not read logs, while other apps do.
    // After I implemented libsu permission could be got. So i took a look at libsu code
    // and tried to do the same here
    private fun createProcess(commands: Array<out String>): Process? {
        val process = runCatching { Runtime.getRuntime().exec("su") }.getOrNull() ?: return null

        return runCatching {
            process.outputStream.run {
                write(commands.joinToString(" ") { it.shellQuote() }.encodeToByteArray())
                write('\n'.code)
                flush()
            }

            process
        }.getOrElse {
            // A denied su prompt makes the write fail with "Broken pipe". The process was
            // already forked, so destroy it and close its pipes - otherwise every attempt
            // leaked a su process and three file descriptors
            runCatching { process.destroy() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }

            null
        }
    }

    override fun execute(vararg command: String): TerminalProcess? = createProcess(command)?.run {
        val process = this

        TerminalProcess(
            output = inputStream,
            error = errorStream,
            input = outputStream,
            destroy = {
                runCatching { process.destroy() }
                if (process.isAlive) runCatching { process.destroyForcibly() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            },
        )
    }

    /**
     * Closes the cached shell without ever opening a `su` prompt.
     *
     * `getShell()` blocks until the user answers the root dialog; exit() runs after every
     * stop/restart/switch-terminal, so a revoked or unanswered grant turned "stop logging"
     * into a hung IO thread plus an unexpected root prompt. Only a granted shell is closed,
     * and even that behind a deadline.
     */
    override suspend fun exit() {
        withContext(ioDispatcher) {
            if (runCatching { Shell.isAppGrantedRoot() }.getOrNull() != true) return@withContext

            runWithDeadline(probeGate, probeThread, ROOT_PROBE_TIMEOUT_MS, Unit) {
                runCatching { Shell.getShell().waitAndClose() }
                Unit
            }
        }
    }
}

/**
 * Quotes one argument for the `su` shell. Arguments were previously joined with a bare space,
 * so `executeNow("sh", "-c", "script with spaces")` reached `sh` as several unrelated words
 * (and `&`, `;`, redirections in a script were parsed by the outer shell). Safe tokens are left
 * untouched; everything else is wrapped in single quotes with embedded quotes escaped.
 */
private fun String.shellQuote(): String =
    if (isNotEmpty() && all { it.isLetterOrDigit() || it in "_./:=@%+,-" }) {
        this
    } else {
        "'" + replace("'", "'\\''") + "'"
    }

/** Bounded wait for the root dialog: a probe must never outlive the start-up path. */
private const val ROOT_PROBE_TIMEOUT_MS = 5_000L

/**
 * How long a negative (not granted / unanswered) probe is trusted before probing again.
 *
 * The logging start-up probes the root backend several times per session; re-opening `su`
 * every time cost up to [ROOT_PROBE_TIMEOUT_MS] before logcat could even start.
 */
private const val UNAVAILABLE_CACHE_MS = 30_000L

/** The interactive root prompt waits for the user to answer, so it gets a longer budget. */
private const val ROOT_ACCESS_TIMEOUT_MS = 25_000L

/** Concurrent root commands allowed; a hung one keeps its slot until the thread returns. */
private const val ROOT_EXEC_THREADS = 2

/** Deadline of one [RootTerminal.executeNow] command. */
private const val ROOT_EXECUTE_TIMEOUT_MS = 30_000L
