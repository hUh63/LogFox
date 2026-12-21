package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.data.LoggingRepository
import com.f0x1d.logfox.feature.logging.api.domain.SurvivalLogSink
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.di.RootTerminal
import com.f0x1d.logfox.feature.terminals.api.di.ShizukuTerminal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shell/root-hosted logcat ring writer. See [SurvivalLogSink].
 *
 * The writer is started with `nohup` through a privileged terminal, so its parent is the
 * Shizuku / su daemon rather than LogFox: when lmkd kills LogFox under memory pressure the
 * writer keeps going and the ring file still holds the lines from the gap on the next start,
 * where they are fed through the normal pipeline (buffer, crash detection, recordings). The
 * ring is bounded (`-r 1024 -n 2`: three 1 MB files at most), so a writer left behind across
 * a reboot-less night costs a few MB of /data/local/tmp at most.
 */
@Singleton
internal class SurvivalLogSinkImpl @Inject constructor(
    private val loggingRepository: LoggingRepository,
    @ShizukuTerminal private val shizukuTerminal: Terminal,
    @RootTerminal private val rootTerminal: Terminal,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : SurvivalLogSink {

    /** Terminal that owns the writer started/resumed in this process, if any. */
    @Volatile
    private var activeHost: Terminal? = null

    private fun isPrivileged(terminal: Terminal): Boolean =
        terminal.type == TerminalType.Root ||
            terminal.type == TerminalType.Shizuku ||
            // An ADB shell runs as the shell user too, so /data/local/tmp and the pid file are
            // as writable as they are through Shizuku
            terminal.type == TerminalType.Adb

    /**
     * Picks the terminal that will run the writer: the selected one when it is privileged,
     * otherwise Shizuku or root when either is usable (non-interactive check, never prompts).
     */
    private suspend fun hostFor(terminal: Terminal): Terminal? {
        if (isPrivileged(terminal)) return terminal

        // A writer already verified in this process knows a working host; re-reading through
        // the same one avoids probing again (and keeps a root-hosted sink readable)
        activeHost?.let { return it }

        if (runCatching { shizukuTerminal.isSupported() }.getOrDefault(false)) {
            return shizukuTerminal
        }

        if (runCatching { rootTerminal.isSupported() }.getOrDefault(false)) {
            return rootTerminal
        }

        return null
    }

    override suspend fun ensureStarted(terminal: Terminal): Boolean {
        val host = hostFor(terminal) ?: return false

        // Always ask the pid file: checking is one cheap shell call at collection start, and
        // it also heals a writer that died meanwhile (lmkd, Shizuku restart) instead of
        // trusting a flag from a previous start
        val output = runCatching {
            host.executeNow("sh", "-c", START_SCRIPT).output
        }.onFailure { Timber.w(it, "Starting the survival log sink failed") }
            .getOrDefault("")

        val running = output.contains(MARKER_STARTED) || output.contains(MARKER_RUNNING)

        if (running) {
            activeHost = host
        } else {
            Timber.w("Survival log sink not running: %s", output.trim().take(200))
        }

        return running
    }

    override suspend fun stop(terminal: Terminal) {
        val host = if (isPrivileged(terminal)) terminal else activeHost ?: return

        if (activeHost?.type == host.type) activeHost = null
        stopInternal(host)
    }

    override suspend fun stopActive() {
        val host = activeHost ?: return
        activeHost = null
        stopInternal(host)
    }

    private suspend fun stopInternal(terminal: Terminal) {
        runCatching {
            terminal.executeNow("sh", "-c", STOP_SCRIPT)
        }.onFailure { Timber.w(it, "Stopping the survival log sink failed") }
    }

    override fun recentLines(
        terminal: Terminal,
        startingId: Long,
        afterTime: Long?,
    ): Flow<LogLine> = flow {
        val host = hostFor(terminal) ?: return@flow

        var nextId = startingId

        try {
            loggingRepository.parseDump(
                terminal = host,
                command = arrayOf("sh", "-c", READ_SCRIPT),
                startingId = 0L,
            ).collect { line ->
                if (afterTime != null && line.dateAndTime <= afterTime) return@collect

                // parseDump numbered from 0 (filtered records would leave gaps); the live
                // buffer expects the ids of a session to be contiguous
                emit(line.copy(id = nextId))
                nextId++
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Reading the survival log sink failed")
        }
    }.flowOn(ioDispatcher)

    private companion object {
        const val SINK_DIR = "/data/local/tmp/logfox-sink"

        const val MARKER_STARTED = "VD_SINK_STARTED"
        const val MARKER_RUNNING = "VD_SINK_RUNNING"

        /**
         * One line of shell: reuse a live writer (pid file + kill -0), otherwise start a new
         * one detached with nohup. The subshell lowers the OOM score where permitted (root)
         * and `exec`s logcat so the pid recorded in the file is logcat's own. stdout/stderr
         * are redirected so `executeNow` does not wait on the pipe and the command returns.
         */
        const val START_SCRIPT =
            "d=$SINK_DIR; mkdir -p \$d || exit 1; " +
                "if [ -f \$d/pid ] && kill -0 \$(cat \$d/pid) 2>/dev/null; then " +
                "echo $MARKER_RUNNING; exit 0; fi; " +
                "rm -f \$d/pid; " +
                "(echo -1000 > /proc/self/oom_score_adj 2>/dev/null; " +
                "exec logcat -v uid -v epoch -f \$d/logcat -r 1024 -n 2) >/dev/null 2>&1 & " +
                "echo \$! > \$d/pid; echo $MARKER_STARTED"

        const val STOP_SCRIPT =
            "d=$SINK_DIR; " +
                "if [ -f \$d/pid ]; then kill \$(cat \$d/pid) 2>/dev/null; fi; " +
                "rm -f \$d/pid \$d/logcat \$d/logcat.1 \$d/logcat.2 2>/dev/null; " +
                "echo VD_SINK_STOPPED"

        /**
         * Tail of the ring: the previous rotated file (older part of a long gap) followed by
         * the current one. Bounded at ~2 MB so recovery on start stays cheap.
         */
        const val READ_SCRIPT =
            "d=$SINK_DIR; " +
                "if [ -f \$d/logcat.1 ]; then tail -c 1048576 \$d/logcat.1; fi; " +
                "if [ -f \$d/logcat ]; then tail -c 1048576 \$d/logcat; fi; " +
                "true"
    }
}
