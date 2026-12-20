package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.data.LoggingRepository
import com.f0x1d.logfox.feature.logging.api.domain.CrashBufferDump
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class CrashBufferDumpImpl @Inject constructor(
    private val loggingRepository: LoggingRepository,
) : CrashBufferDump {

    override fun lines(terminal: Terminal, maxLines: Int): Flow<LogLine> = loggingRepository.parseDump(
        terminal = terminal,
        // Only the `crash` ring: `-b crash` keeps this dump tiny compared to the whole buffer,
        // and `-t` bounds the work even when the ring is full of old crashes. `-d` exits at once
        command = arrayOf(
            "logcat",
            "-b", "crash",
            "-d",
            "-v", "uid",
            "-v", "epoch",
            "-t", maxLines.toString(),
        ),
        startingId = 0L,
    )
}
