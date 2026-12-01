package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.core.di.DefaultDispatcher
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.ArrayDeque
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class LogsBufferDataSourceImpl @Inject constructor(
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : LogsBufferDataSource {

    // An ArrayDeque hands out a contiguous snapshot and keeps the tail inserts cheap; the
    // LinkedList version chased a node per line on every getAll() (once per update tick)
    private val buffer = ArrayDeque<LogLine>()
    private val mutex = Mutex()

    override suspend fun add(logLine: LogLine, limit: Int) = withContext(defaultDispatcher) {
        mutex.withLock {
            buffer.add(logLine)

            // A limit of 0 (the setting accepted it) made every line evict itself: the list
            // was always empty and lastLog() was always null, so restarts reset ids to 0 and
            // crash context collection silently stopped working
            val effectiveLimit = limit.coerceAtLeast(1)

            while (buffer.size > effectiveLimit) {
                buffer.removeFirst()
            }

            // Any mutation invalidates the shared snapshot
            snapshot = null
        }
    }

    // Cache of the last snapshot. Several consumers (the list mapper, the MCP server, crash
    // dumps, the floating window) call getAll() within the same update cycle; without this
    // each of them copied the whole buffer (tens of thousands of references) for nothing.
    private var snapshot: List<LogLine>? = null

    override suspend fun getAll(): List<LogLine> = withContext(defaultDispatcher) {
        mutex.withLock {
            snapshot ?: buffer.toList().also { snapshot = it }
        }
    }

    override suspend fun clear() = withContext(defaultDispatcher) {
        mutex.withLock {
            buffer.clear()
            snapshot = null
        }
    }

    override suspend fun lastLog(): LogLine? = withContext(defaultDispatcher) {
        // lastOrNull() is the Iterable extension and walks the whole deque; ArrayDeque has an
        // O(1) peekLast(), and this runs on every collected line
        mutex.withLock { buffer.peekLast() }
    }
}
