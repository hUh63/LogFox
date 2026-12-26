package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Serializes the two writers of [LogsDataSource]: the periodic publisher and "clear logs".
 *
 * The publisher used to do `snapshot = buffer.getAll()` followed by `logsDataSource.updateLogs()`
 * with nothing in between, while `ClearLogsUseCaseImpl` did `buffer.clear()` then
 * `updateLogs(emptyList())`. A snapshot taken just before the clear could be written just after
 * it, putting the cleared lines back on screen until the next tick. Both now go through this
 * singleton under one mutex, and the identity check that skips idle ticks lives here too.
 */
@Singleton
internal class LogsPublishCoordinator @Inject constructor(
    private val logsBufferDataSource: LogsBufferDataSource,
    private val logsDataSource: LogsDataSource,
) {

    private val mutex = Mutex()

    private var lastPushed: List<LogLine>? = null

    suspend fun publishIfChanged() {
        mutex.withLock {
            val logs = logsBufferDataSource.getAll()

            // The buffer hands out the same instance while nothing changed, so this turns an
            // idle tick into no work at all: no StateFlow write, no main-thread hop, no reducer
            if (logs !== lastPushed) {
                lastPushed = logs
                logsDataSource.updateLogs(logs)
            }
        }
    }

    suspend fun clear() {
        mutex.withLock {
            logsBufferDataSource.clear()
            logsDataSource.updateLogs(emptyList())
            // Not the buffer's cached empty snapshot: the next publish has to emit even if the
            // buffer's first snapshot after the clear is a different instance of the same size
            lastPushed = null
        }
    }
}
