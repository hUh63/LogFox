package com.f0x1d.logfox.feature.logging.api.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import kotlinx.coroutines.flow.Flow

interface LoggingRepository {

    companion object {
        /**
         * The three buffers every collector reads, spelled out.
         *
         * `events` and `radio` are deliberately left out: their records have a completely
         * different text format (`event[N]`, `[R]`), so the line parser would drop them or
         * fold them into the previous record as continuation lines.
         */
        val COMMAND = arrayOf("logcat", "-b", "main,system,crash", "-v", "uid", "-v", "epoch")

        val DUMP_FLAG = arrayOf("-d")
    }

    fun startLogging(
        terminal: Terminal,
        startingId: Long = 0,
        startLogsTime: Long? = null,
    ): Flow<LogLine>

    fun dumpLogs(terminal: Terminal): Flow<LogLine>

    /**
     * Parses the output of an arbitrary logcat-format dump [command] (e.g. a saved ring file
     * read with `tail`) the same way [startLogging] does: continuation lines are folded into
     * the preceding record, internal diagnostic lines are dropped, and ids start at
     * [startingId]. The flow completes when the command exits.
     */
    fun parseDump(
        terminal: Terminal,
        command: Array<String>,
        startingId: Long = 0L,
    ): Flow<LogLine>
}
