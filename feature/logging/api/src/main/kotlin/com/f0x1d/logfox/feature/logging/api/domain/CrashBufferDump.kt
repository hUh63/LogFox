package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import kotlinx.coroutines.flow.Flow

/**
 * Reads what is left in logcat's dedicated `crash` ring.
 *
 * A crash that happened while nobody was collecting (the process of this app was dead, the
 * service was stopped, logging was off) is still there: the `crash` buffer is not cleared by
 * a crash surviving in it. Reading it is a one-shot dump, not a stream, so the lines it
 * returns are history and must be handled as such by the crash detectors.
 */
interface CrashBufferDump {

    /**
     * Parses at most [maxLines] of the most recent lines of the `crash` buffer as a finite
     * flow. The command's output format matches the live collector (`-v uid -v epoch`).
     */
    fun lines(terminal: Terminal, maxLines: Int = DEFAULT_MAX_LINES): Flow<LogLine>

    companion object {
        /** Enough for a long crash loop, small enough to keep the dump cheap to parse. */
        const val DEFAULT_MAX_LINES = 2000
    }
}
