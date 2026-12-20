package com.f0x1d.logfox.feature.crashes.impl.data.reader.base

import android.os.SystemClock
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.CrashType
import com.f0x1d.logfox.feature.crashes.impl.data.AppInfoDataSource
import com.f0x1d.logfox.feature.crashes.impl.data.CrashCollectorDataSource
import com.f0x1d.logfox.feature.crashes.impl.data.CrashDataSource
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal abstract class BaseCrashDataSource(
    private val appInfoDataSource: AppInfoDataSource,
    private val crashCollectorDataSource: CrashCollectorDataSource,
) : CrashDataSource {

    protected abstract val crashType: CrashType
    protected open val timeBufferMs: Long = TIME_BUFFER_MS

    private var collecting = false
    private var collectionStartElapsed = 0L
    private var firstLine: LogLine? = null
    private val collectedLines = mutableListOf<LogLine>()

    /** Whether the block currently being collected comes from the crash-buffer backfill. */
    private var pendingBackfill = false

    abstract fun isFirstLine(line: LogLine): Boolean

    abstract fun extractPackageName(lines: List<LogLine>): String

    open fun filterLines(lines: MutableList<LogLine>) = Unit

    open fun shouldContinueCollecting(line: LogLine): Boolean {
        // Continue if within time window (crashes can have interleaved output). Monotonic
        // clock: a wall-clock jump used to extend or cut the window at random
        if (collectionStartElapsed + timeBufferMs > SystemClock.elapsedRealtime()) return true

        // Fall back to PID checking
        val first = firstLine ?: return false
        return first.pid == line.pid
    }

    override suspend fun process(line: LogLine, backfill: Boolean) {
        if (!collecting) {
            tryStartCollecting(line, backfill)
            return
        }

        // A crash loop: the same process crashing twice in a row. With `timeBufferMs == 0`
        // (Java, ANR) the PID fallback above answered "same pid, keep collecting", so the
        // second `FATAL EXCEPTION` was swallowed into the first crash's block and one of the
        // two crashes disappeared. A line that starts a crash always closes the open block
        if (isFirstLine(line)) {
            emitCrashIfValid()
            tryStartCollecting(line, backfill)
            return
        }

        if (shouldContinueCollecting(line)) {
            // A mis-detected first line (or a very chatty window) used to let the block grow
            // without bound. Keep a generous ceiling instead of an arbitrary small limit
            if (collectedLines.size < MAX_COLLECTED_LINES) collectedLines.add(line)
        } else {
            emitCrashIfValid()
            tryStartCollecting(line, backfill)
        }
    }

    override suspend fun flushPending(force: Boolean) {
        if (!collecting) return

        // Still inside the collection window: more lines may belong to this crash. The
        // final flush (logging stopped) opts out so a pending crash is not lost.
        if (!force && collectionStartElapsed + timeBufferMs > SystemClock.elapsedRealtime()) return

        emitCrashIfValid()
    }

    private fun tryStartCollecting(line: LogLine, backfill: Boolean) {
        if (isFirstLine(line)) {
            collecting = true
            collectionStartElapsed = SystemClock.elapsedRealtime()
            firstLine = line
            pendingBackfill = backfill
            collectedLines.clear()
            collectedLines.add(line)
        }
    }

    private suspend fun emitCrashIfValid() {
        try {
            filterLines(collectedLines)

            if (collectedLines.isNotEmpty()) {
                val crash = createAppCrash(
                    packageName = extractPackageName(collectedLines),
                    lines = collectedLines,
                )
                crashCollectorDataSource.collectCrash(
                    appCrash = crash,
                    logLines = collectedLines.toList(),
                    backfill = pendingBackfill,
                )
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            // process() must return to tryStartCollecting() even when this crash fails,
            // otherwise the *next* crash's first line was consumed and never detected
            Timber.e(throwable, "Failed to collect a crash")
        } finally {
            // Always reset. A single failure used to leave `collecting` stuck on true, so no
            // crash was detected again for the rest of the process and `collectedLines`
            // kept growing without bound.
            collecting = false
            firstLine = null
            pendingBackfill = false
            collectedLines.clear()
        }
    }

    private fun createAppCrash(
        packageName: String,
        lines: List<LogLine>,
    ) = AppCrash(
        appName = appInfoDataSource.getAppName(packageName),
        packageName = packageName,
        crashType = crashType,
        dateAndTime = lines.firstOrNull()?.dateAndTime ?: System.currentTimeMillis(),
    )

    private companion object {
        const val TIME_BUFFER_MS = 1000L
        const val MAX_COLLECTED_LINES = 5000
    }
}
