package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import kotlinx.coroutines.flow.Flow

/**
 * Detached, shell-side logcat writer ("survival logging").
 *
 * The app's own logcat reader runs inside LogFox's process (or as its child), so when the
 * system kills LogFox under memory pressure - a single app eating all RAM makes lmkd reap
 * everything that can be reaped - the reader dies with it and the minutes around the incident
 * are gone. A process started through Shizuku (uid shell) or root is outside the app's process
 * group and keeps running after LogFox is killed: it keeps writing logcat into a bounded ring
 * file on disk. On the next start LogFox reads the tail of that file and feeds the lines
 * through the normal pipeline (buffer, crash detection, recording, broadcasts), so crashes
 * that happened while LogFox was dead are still found and stored.
 *
 * Only privileged terminals can host such a process (the default in-app terminal is the app
 * process itself); when the visible backend is the default terminal the writer is hosted by
 * Shizuku or root if either is available.
 */
interface SurvivalLogSink {

    /**
     * Makes sure a detached logcat writer is running: hosted by [terminal] when it is
     * privileged (Shizuku / root), otherwise by whichever of those is available, so survival
     * logging works even when the visible backend is the in-app default terminal. Idempotent:
     * reuses a writer started by an earlier session. Returns true when a writer is running.
     */
    suspend fun ensureStarted(terminal: Terminal): Boolean

    /** Stops the detached writer and deletes its ring files (explicit stop / terminal switch). */
    suspend fun stop(terminal: Terminal)

    /** Stops the writer started with whichever terminal was used last, if any. */
    suspend fun stopActive()

    /**
     * Reads the tail of the ring file as parsed lines, dropping records strictly older than
     * [afterTime] (epoch millis, null = keep everything) and renumbering ids from
     * [startingId]. When [afterLine] is given, a record with the *same* timestamp is dropped
     * only if its content is identical to [afterLine]: logcat emits many lines per millisecond,
     * so a timestamp-only cursor lost every new line written in the same millisecond as the
     * last buffered one. Best effort: yields nothing on failure.
     */
    fun recentLines(
        terminal: Terminal,
        startingId: Long,
        afterTime: Long?,
        afterLine: LogLine? = null,
    ): Flow<LogLine>
}
