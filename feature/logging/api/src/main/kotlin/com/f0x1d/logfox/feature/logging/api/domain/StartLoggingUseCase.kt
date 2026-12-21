package com.f0x1d.logfox.feature.logging.api.domain

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import kotlinx.coroutines.flow.Flow

interface StartLoggingUseCase {
    /**
     * @param pid when positive, only the lines of that process are collected (`--pid=<pid>`);
     * `null` collects every process.
     */
    operator fun invoke(
        terminal: Terminal,
        startingId: Long = 0,
        lastLogTime: Long? = null,
        pid: Int? = null,
    ): Flow<LogLine>
}
