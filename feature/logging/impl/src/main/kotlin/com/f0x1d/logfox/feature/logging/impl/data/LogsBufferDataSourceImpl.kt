package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The rolling log buffer, stored as fixed-size blocks instead of one flat list.
 *
 * A full buffer evicts exactly as many lines as it appends, so the "snapshot" every consumer
 * reads used to be rebuilt once per update tick: `ArrayDeque.toList()` copied all 10k references,
 * several times a second, for a window whose contents changed by a handful of lines.
 *
 * Here a snapshot only copies the block pointers (a few dozen references), the blocks themselves
 * are shared between snapshots, and appending into a block that a live snapshot still references
 * copies just that one block first. Readers still get an immutable `List<LogLine>` with the same
 * identity semantics as before (a snapshot instance never changes).
 */
@Singleton
internal class LogsBufferDataSourceImpl @Inject constructor() : LogsBufferDataSource {

    private val mutex = Mutex()

    /** Lines per block. A block is copied at most once per snapshot, so larger is not better. */
    private val blocks = ArrayList<Array<LogLine?>>()

    /** Used slots in the last block (0..[BLOCK_SIZE]). */
    private var tailFill = 0

    /** Slots of the first block that were already evicted. */
    private var headSkip = 0

    /** Number of lines in the window: total slots minus [headSkip]. */
    private var total = 0

    /**
     * Bumped on every mutation. A cached snapshot is only reusable when this did not move: the
     * window size alone is not a change indicator, because a full buffer evicts as many lines
     * as it appends and therefore keeps the same size while its contents change.
     */
    private var revision = 0L

    private var snapshot: Snapshot? = null

    // Every operation here is a handful of in-memory instructions behind a mutex. They used
    // to run inside withContext(defaultDispatcher), i.e. one dispatcher hop *per log line*:
    // at a few thousand lines per second that was thousands of context switches per second,
    // all of them to perform a list insert. A coroutine mutex is safe from any thread, so the
    // hop was pure overhead on the hottest path in the app.
    override suspend fun add(logLine: LogLine, limit: Int) {
        mutex.withLock {
            // A limit of 0 (the setting accepted it) made every line evict itself: the list
            // was always empty and lastLog() was always null, so restarts reset ids to 0 and
            // crash context collection silently stopped working
            val effectiveLimit = limit.coerceAtLeast(1)

            if (blocks.isEmpty() || tailFill == BLOCK_SIZE) {
                blocks.add(arrayOfNulls(BLOCK_SIZE))
                tailFill = 0
            } else if (snapshot?.shares(blocks.last()) == true) {
                // The block a live snapshot still reads is about to be written: give the buffer
                // its own copy and let the snapshot keep the untouched one
                blocks[blocks.size - 1] = blocks[blocks.size - 1].copyOf()
            }

            blocks[blocks.size - 1][tailFill] = logLine
            tailFill++
            total++
            revision++

            while (total > effectiveLimit && blocks.isNotEmpty()) {
                var first = blocks[0]

                // A live snapshot still reads the slots about to be evicted: copy the block
                // first so nulling them cannot change a snapshot promised to be immutable
                if (snapshot?.referencesHead(first) == true) {
                    first = first.copyOf()
                    blocks[0] = first
                }

                // Release the evicted line: keeping the reference pinned up to BLOCK_SIZE-1
                // dead lines (a multi-line stack trace can be hundreds of KB)
                first[headSkip] = null
                headSkip++
                total--

                if (headSkip >= first.size) {
                    blocks.removeAt(0)
                    headSkip = 0
                }
            }
        }
    }

    override suspend fun getAll(): List<LogLine> = mutex.withLock {
        val cached = snapshot

        if (cached != null && cached.revision == revision) return@withLock cached

        // O(blocks): the lines themselves are not touched
        Snapshot(blocks.toTypedArray(), headSkip, total, revision).also { snapshot = it }
    }

    override suspend fun size(): Int = mutex.withLock {
        // O(1): never builds the snapshot just to count it
        total
    }

    override suspend fun clear() {
        mutex.withLock {
            blocks.clear()
            headSkip = 0
            tailFill = 0
            total = 0
            revision++
            snapshot = null
        }
    }

    override suspend fun lastLog(): LogLine? = mutex.withLock {
        if (total == 0) null else blocks[blocks.size - 1][tailFill - 1]
    }

    private class Snapshot(
        private val blockRefs: Array<Array<LogLine?>>,
        private val headSkip: Int,
        override val size: Int,
        val revision: Long,
    ) : AbstractList<LogLine>() {

        fun shares(block: Array<LogLine?>): Boolean =
            blockRefs.isNotEmpty() && blockRefs[blockRefs.size - 1] === block

        /**
         * Whether this snapshot still reads [block] at the head (used for copy-on-evict).
         * Only blocks[0] is ever mutated in place, so checking the first referenced block is
         * enough; scanning every block on each evicted line was wasted work on the hot path.
         */
        fun referencesHead(block: Array<LogLine?>): Boolean =
            blockRefs.isNotEmpty() && blockRefs[0] === block

        /**
         * Walks the blocks instead of indexing through [get]: a full pass over a 10k-line
         * window (search, stats, export) pays a division and a bounds check per line through
         * [get], which this avoids while keeping the same order.
         */
        override fun iterator(): Iterator<LogLine> = object : Iterator<LogLine> {

            private var index = 0
            private var blockIndex = headSkip / BLOCK_SIZE
            private var offsetInBlock = headSkip % BLOCK_SIZE

            override fun hasNext(): Boolean = index < size

            override fun next(): LogLine {
                if (index >= size) throw NoSuchElementException()

                if (offsetInBlock == BLOCK_SIZE) {
                    blockIndex++
                    offsetInBlock = 0
                }

                val line = blockRefs[blockIndex][offsetInBlock]
                    ?: throw IllegalStateException("unfilled slot at $blockIndex/$offsetInBlock")

                offsetInBlock++
                index++

                return line
            }
        }

        override fun get(index: Int): LogLine {
            if (index < 0 || index >= size) {
                throw IndexOutOfBoundsException("index=$index, size=$size")
            }

            val position = headSkip + index
            val blockIndex = position / BLOCK_SIZE

            return blockRefs[blockIndex][position - blockIndex * BLOCK_SIZE]
                ?: throw IllegalStateException("unfilled slot at $position")
        }
    }

    private companion object {
        const val BLOCK_SIZE = 256
    }
}
