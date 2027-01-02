@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)

package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.data.LogLineParser
import com.f0x1d.logfox.feature.logging.api.data.LoggingRepository
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.exception.TerminalNotSupportedException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class LoggingRepositoryImpl @Inject constructor(
    private val logLineParser: LogLineParser,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : LoggingRepository {

    override fun startLogging(
        terminal: Terminal,
        startingId: Long,
        startLogsTime: Long?,
        pid: Int?,
    ): Flow<LogLine> = flow {
        val formattedTimestamp = startLogsTime?.let { effectiveStartTime(it) }
            ?.takeIf { it > 0L }
            ?.let { formatTimestampForLogcat(it) }

        val command = LoggingRepository.command(pid) + if (formattedTimestamp == null) {
            emptyArray()
        } else {
            arrayOf("-T", formattedTimestamp)
        }
        Timber.d("Starting logging with command: ${command.joinToString(" ")}")

        emitLines(
            terminal = terminal,
            command = command,
            startingId = startingId,
            // Silence is normal: poll less often and tolerate many idle windows instead of
            // tearing logcat down and spawning it again every minute
            readLineTimeout = IDLE_POLL_INTERVAL,
            idleRetries = MAX_IDLE_POLLS,
        )
    }.flowOn(ioDispatcher)

    override fun dumpLogs(terminal: Terminal): Flow<LogLine> = flow {
        // A dump is a one-off snapshot of the whole buffer: never narrowed to one process
        val command = LoggingRepository.command() + LoggingRepository.DUMP_FLAG

        emitLines(
            terminal = terminal,
            command = command,
            startingId = 0,
            readLineTimeout = 1.seconds,
            // A dump writes once and exits: one idle window is enough to know it is done
            idleRetries = 1,
        )
    }.flowOn(ioDispatcher)

    override fun parseDump(
        terminal: Terminal,
        command: Array<String>,
        startingId: Long,
    ): Flow<LogLine> = flow {
        val parsedLines = emitLines(
            terminal = terminal,
            command = command,
            startingId = startingId,
            readLineTimeout = 1.seconds,
            // The producer is a finite dump (tail/sh): a silent window means it is done.
            // One window was too tight: a big dump (a saved ring file, the crash buffer) can
            // stay silent for several seconds between chunks and the rest was dropped
            idleRetries = DUMP_IDLE_RETRIES,
        )

        Timber.d("Dump finished: $parsedLines lines from ${command.joinToString(" ")}")
    }.flowOn(ioDispatcher)

    private suspend fun FlowCollector<LogLine>.emitLines(
        terminal: Terminal,
        command: Array<String>,
        startingId: Long,
        readLineTimeout: Duration,
        idleRetries: Int,
    ): Int {
        if (terminal.isSupported().not()) {
            Timber.d("Terminal $terminal is not supported")
            throw TerminalNotSupportedException()
        }

        val process = terminal.execute(*command) ?: throw TerminalNotSupportedException()
        val ownPid = android.os.Process.myPid().toString()
        Timber.d("Started process")

        // A dedicated reader thread blocks inside readLine(), i.e. the kernel wakes it up the
        // moment logcat writes a line. The previous implementation polled `ready()` every
        // 100 ms from a coroutine: that cost ten wake-ups per second while idle and could add
        // up to 100 ms of latency to every line. A blocking read is neither polled nor
        // delayed, and it stays cancellable because destroying the process closes the pipe
        // and makes readLine() return null.
        val lines = Channel<String>(capacity = READER_BUFFER)

        val readerThread = Thread({
            try {
                process.output.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break

                        // Backpressure, not loss: when the consumer is behind, block here until
                        // it catches up (which also stalls logcat through the pipe buffer)
                        val sent = lines.trySend(line)

                        if (sent.isFailure) {
                            // A closed channel (collection stopped) is not backpressure: calling
                            // runBlocking { send() } on it just built an event loop and threw
                            if (sent.isClosed) break

                            runBlocking { lines.send(line) }
                        }
                    }
                }
            } catch (throwable: Throwable) {
                // Pipe closed / process killed - a normal way for this thread to end
                Timber.d("Reader thread stopped: ${throwable.message}")
            } finally {
                lines.close()
            }
        }, "logcat-reader").apply {
            isDaemon = true
            start()
        }

        var idsCounter = startingId
        Timber.d("Starting with id $idsCounter")

        // Only ever used to report how much a *dump* produced: a truncated dump used to be
        // completely silent, so there was no way to tell a short dump from a broken one
        var emittedLines = 0

        try {
            // A record is held back until the next header line shows up, so continuation
            // lines (stack traces, messages with newlines) can be appended to it instead
            // of being dropped
            var pending: LogLine? = null
            val continuation = StringBuilder()
            val batch = ArrayList<String>(PARSE_BATCH_LINES)
            var idleWaits = 0

            // Continuation lines only extend the text of the pending record. Building that text
            // with `String + String` rebuilt the whole record on every appended line, so a
            // 200-line stack trace copied its first lines ~200 times; the builder is joined
            // once, when the record is emitted.
            suspend fun flushPending() {
                val current = pending ?: return

                pending = null

                if (continuation.isEmpty()) {
                    emittedLines++
                    emit(current)
                } else {
                    emittedLines++
                    emit(
                        current.copy(
                            content = current.content + continuation,
                            originalContent = current.originalContent + continuation,
                        ),
                    )

                    continuation.setLength(0)
                }
            }

            // Applies one parsed line to the record state machine. Kept local so the receive
            // loop can hand it a whole batch from the native parser, line by line, with exactly
            // the same continuation / internal-line rules as before.
            suspend fun accept(line: String, logLine: LogLine?) {
                if (logLine == null) {
                    // `--------- beginning of main` and friends are separators, not content
                    if (pending != null && !line.startsWith("---------")) {
                        continuation.append('\n').append(line)
                    }

                    return
                }

                // Drop our own diagnostic lines. logcat has no pid exclusion, so everything
                // LogFox writes to logcat comes right back through this stream: a log call in
                // render() produced a new line, which produced a new render, and so on - a
                // self-feeding loop that flooded the list. Filter by our own pid as well:
                // Timber and printStackTrace lines use tags that keep changing with the call
                // site, so a tag list alone let them through
                if (logLine.pid == ownPid || logLine.tag in INTERNAL_DIAGNOSTIC_TAGS) {
                    flushPending()

                    return
                }

                flushPending()

                pending = logLine
            }

            // A dump (tail/sh) or a survival-sink gap can take a moment before its first line
            // arrives. The same short idle budget used for a live stream ended the flow after
            // ~1 s and silently dropped the whole dump
            var firstLineSeen = false

            while (true) {
                val firstLine: String?

                if (pending == null) {
                    firstLine = withTimeoutOrNull(readLineTimeout) {
                        lines.receiveCatching().getOrNull()
                    }

                    if (firstLine == null) {
                        // EOF (process gone / pipe closed) ends the flow immediately.
                        if (lines.isClosedForReceive) break

                        // Otherwise the device is just quiet. Ending the flow here made the
                        // service respawn logcat every idle window; only give up after many
                        // consecutive idle windows so a *hung* logcat is still replaced
                        val budget = if (firstLineSeen) idleRetries else maxOf(idleRetries, FIRST_LINE_IDLE_RETRIES)
                        if (++idleWaits >= budget) break

                        continue
                    }

                    firstLineSeen = true
                    idleWaits = 0
                } else {
                    // Only hold a record for a moment: waiting a full idle window for a
                    // continuation would delay the last line of a quiet logcat by that much.
                    // tryReceive first: a withTimeoutOrNull per line used to schedule a timer
                    // coroutine for every single logcat line even when it was already queued
                    firstLine = lines.tryReceive().getOrNull()
                        ?: withTimeoutOrNull(CONTINUATION_WINDOW) {
                            lines.receiveCatching().getOrNull()
                        }

                    if (firstLine == null) {
                        flushPending()

                        continue
                    }
                }

                // Logcat writes a dump or a burst as a block of lines that are already sitting
                // in the channel. Draining them in one batch lets `parseAll` hand the whole
                // chunk to the Rust line parser in one JNI call instead of one Kotlin scan per
                // line; a lone live line still goes through the cheap single-line path.
                batch.clear()
                batch.add(firstLine)
                var batchChars = firstLine.length

                while (batch.size < PARSE_BATCH_LINES && batchChars < PARSE_BATCH_CHARS) {
                    val next = lines.tryReceive().getOrNull() ?: break

                    batch.add(next)
                    batchChars += next.length
                }

                val parsedLines = logLineParser.parseAll(idsCounter, batch)
                idsCounter += batch.size

                for (index in batch.indices) {
                    accept(batch[index], parsedLines.getOrNull(index))
                }
            }

            // Do not lose the last record when the stream simply ends
            flushPending()
        } finally {
            Timber.d("Destroying process")
            runCatching {
                process.destroy()
            }
            lines.close()

            // Closing the pipe read end interrupts a readLine() that is blocked on a pipe
            // still held open by a surviving grandchild: Thread.interrupt() alone cannot wake it
            runCatching { process.output.close() }
            runCatching { process.error.close() }
            runCatching { process.input.close() }

            // The reader thread exits on EOF once the process is gone; give it a bounded
            // moment, then interrupt it. A child that survives the kill (a grandchild holding
            // the pipe open) used to park this daemon thread forever - one per restart.
            runCatching { readerThread.interrupt() }
            runCatching { readerThread.join(READER_JOIN_TIMEOUT_MS) }
        }

        return emittedLines
    }

    private fun formatTimestampForLogcat(timeMillis: Long): String {
        val safeMillis = timeMillis.coerceAtLeast(0L)
        val seconds = Math.floorDiv(safeMillis, 1000L)

        // floorMod keeps the fraction non-negative; `%` on a negative timestamp produced an
        // illegal "-T -500" argument that logcat rejected. The fraction is interpreted by
        // position: ".5" means 500 ms, not 5 ms, so it must be zero-padded to three digits.
        val millis = Math.floorMod(safeMillis, 1000L).toString().padStart(3, '0')

        return "$seconds.$millis"
    }

    /**
     * Caps how far back a restarted session replays.
     *
     * `-T <last line time>` is correct for a quick restart, but after the app sat in the
     * background (or the process was frozen) for hours the buffer holds a timestamp from
     * hours ago, and logcat then dumps *everything* since then into the list in one burst:
     * hundreds of thousands of parsed lines, allocations and a frozen UI - which the user
     * reads as "logging broke when I came back". A short overlap keeps the list continuous
     * without the avalanche.
     */
    private fun effectiveStartTime(lastLogTime: Long): Long {
        val now = System.currentTimeMillis()
        val age = now - lastLogTime

        return if (age in 0 until MAX_BACKFILL_WINDOW_MS) {
            lastLogTime
        } else {
            (now - SHORT_BACKFILL_WINDOW_MS).coerceAtLeast(0L)
        }
    }

    private companion object {
        // How long a parsed record is held back waiting for possible continuation lines
        val CONTINUATION_WINDOW = 150.milliseconds

        /** Lines / characters drained per native parse batch (channel capacity is [READER_BUFFER]). */
        const val PARSE_BATCH_LINES = 256
        const val PARSE_BATCH_CHARS = 128 * 1024

        /** Beyond this age the last buffered line is no longer a useful resume point. */
        const val MAX_BACKFILL_WINDOW_MS = 120_000L

        /** Small overlap kept when the last line is too old to replay from. */
        const val SHORT_BACKFILL_WINDOW_MS = 3_000L

        /** Lines buffered between the reader thread and the collector (backpressure). */
        const val READER_BUFFER = 256

        /** Bounded wait for the reader thread to see EOF after the process was destroyed. */
        const val READER_JOIN_TIMEOUT_MS = 500L

        /** Idle windows to wait for the very first line before giving up on a dump/stream. */
        const val FIRST_LINE_IDLE_RETRIES = 5

        /**
         * Idle windows tolerated while reading a finite dump before it is considered finished.
         *
         * One window (~1 s of silence) was too eager: a big dump - a rotated ring file, the
         * `crash` buffer - pauses between chunks, and the rest of the output was silently lost.
         */
        const val DUMP_IDLE_RETRIES = 4

        /** How often a silent stream is checked for liveness (no polling, just a timeout). */
        val IDLE_POLL_INTERVAL = 30.seconds

        /** Consecutive silent windows (~10 min) before the stream is considered dead. */
        const val MAX_IDLE_POLLS = 20

        /** Tags this app writes about itself; never fed back into the log list. */
        val INTERNAL_DIAGNOSTIC_TAGS = setOf(
            "LogFoxLogs",
            "LogFoxStore",
            "LogFoxDialog",
            "LogFoxTerminal",
        )
    }
}
