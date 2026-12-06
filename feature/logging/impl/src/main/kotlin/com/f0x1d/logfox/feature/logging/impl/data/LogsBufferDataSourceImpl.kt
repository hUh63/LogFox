package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.ArrayDeque
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class LogsBufferDataSourceImpl @Inject constructor() : LogsBufferDataSource {

    // An ArrayDeque hands out a contiguous snapshot and keeps the tail inserts cheap; the
    // LinkedList version chased a node per line on every getAll() (once per update tick)
    private val buffer = ArrayDeque<LogLine>()
    private val mutex = Mutex()

    // Every operation here is a handful of in-memory instructions behind a mutex. They used
    // to run inside withContext(defaultDispatcher), i.e. one dispatcher hop *per log line*:
    // at a few thousand lines per second that was thousands of context switches per second,
    // all of them to perform a list insert. A coroutine mutex is safe from any thread, so the
    // hop was pure overhead on the hottest path in the app.
    override suspend fun add(logLine: LogLine, limit: Int) {
        mutex.withLock {
            buffer.addLast(logLine)

            // A limit of 0 (the setting accepted it) made every line evict itself: the list
            // was always empty and lastLog() was always null, so restarts reset ids to 0 and
            // crash context collection silently stopped working
            val effectiveLimit = limit.coerceAtLeast(1)
            var evicted = false

            while (buffer.size > effectiveLimit) {
                buffer.removeFirst()
                evicted = true
            }

            // A tail append without eviction leaves the previous snapshot a valid (smaller)
            // version of the buffer. Dropping it on every single line made every consumer
            // re-copy the whole 10k-row deque on each tick; getAll() can rebuild once per
            // tick instead, which is one contiguous copy.
            if (evicted) snapshot = null
            snapshotSize = if (snapshot == null) 0 else buffer.size
        }
    }

    // Cache of the last snapshot. Several consumers (the list mapper, the MCP server, crash
    // dumps, the floating window) call getAll() within the same update cycle; without this
    // each of them copied the whole buffer (tens of thousands of references) for nothing.
    private var snapshot: List<LogLine>? = null
    private var snapshotSize = 0

    override suspend fun getAll(): List<LogLine> = mutex.withLock {
        val cached = snapshot

        if (cached != null && cached.size == snapshotSize && snapshotSize == buffer.size) {
            return@withLock cached
        }

        buffer.toList().also {
            snapshot = it
            snapshotSize = it.size
        }
    }

    override suspend fun size(): Int = mutex.withLock {
        // O(1): never builds the snapshot just to count it
        buffer.size
    }

    override suspend fun clear() {
        mutex.withLock {
            buffer.clear()
            snapshot = null
            snapshotSize = 0
        }
    }

    override suspend fun lastLog(): LogLine? = mutex.withLock {
        // ArrayDeque has an O(1) peekLast(); this runs on every collected line
        buffer.peekLast()
    }
}
