package com.f0x1d.logfox.feature.logging.impl.data

import com.f0x1d.logfox.feature.logging.api.model.LogLine
import com.f0x1d.logfox.feature.logging.api.model.LogsSnapshot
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
     * Estimated heap footprint of the lines currently in the window, in bytes.
     *
     * The default display limit is "unlimited", so without this the buffer grew for the whole
     * lifetime of the foreground service and one session of a chatty logcat filled the 256 MB
     * heap: coming back to the list then re-mapped every line and the inflater died with
     * OutOfMemoryError. The budget below is a safety valve on top of the line-count limit: a
     * user who asks for unlimited lines still gets as many as fit, but the buffer can no longer
     * starve the rest of the app.
     */
    private var estimatedBytes = 0L

    /**
     * Raw-line budget: an eighth of the maximum heap (32 MB on a 256 MB heap, 64 MB on 512 MB),
     * clamped so tiny heaps still keep a few thousand lines and big ones do not over-reserve.
     *
     * The rendered side keeps a formatted copy of every visible line (displayText), so the
     * whole app footprint is roughly twice this number plus the row objects - well inside the
     * heap, which is the point of the budget.
     */
    private val memoryBudgetBytes: Long =
        (Runtime.getRuntime().maxMemory() / 8L)
            .coerceIn(MIN_MEMORY_BUDGET_BYTES, MAX_MEMORY_BUDGET_BYTES)

    /** Lines appended in this session, never decremented by an eviction; only [clear] resets it.
     *
     * The "N new lines" chip is a difference of two samples of this counter, so it stays exact
     * when the buffer is full (and therefore evicts as many lines as it appends).
     */
    private var sessionAppendedTotal = 0L

    /**
     * Incremented on every [clear] and carried by every [Snapshot]. Unlike the id range or
     * [sessionAppendedTotal], it still signals a new session after a clear + fast refill.
     */
    private var sessionGeneration = 0L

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
            // The default is "no limit" (0 / negative): nothing is evicted at all. A limit of 0
            // used to mean the opposite - every line evicted itself, the list was always empty
            // and lastLog() was always null, so restarts reset ids to 0 and crash context
            // collection silently stopped working. That behaviour is only ever wanted for a
            // positive limit now, hence the explicit "unlimited" branch instead of a coercion.
            val effectiveLimit = if (limit <= 0) Int.MAX_VALUE else limit

            if (blocks.isEmpty() || tailFill == BLOCK_SIZE) {
                blocks.add(arrayOfNulls(BLOCK_SIZE))
                tailFill = 0
            } else if (snapshot?.references(blocks.last()) == true) {
                // The block a live snapshot still reads is about to be written: give the buffer
                // its own copy and let the snapshot keep the untouched one
                blocks[blocks.size - 1] = blocks[blocks.size - 1].copyOf()
            }

            blocks[blocks.size - 1][tailFill] = logLine
            tailFill++
            total++
            sessionAppendedTotal++
            revision++
            estimatedBytes += estimatedLineBytes(logLine)

            while ((total > effectiveLimit || estimatedBytes > memoryBudgetBytes) && blocks.isNotEmpty()) {
                var first = blocks[0]

                // A live snapshot still reads the slots about to be evicted - not only when
                // this is its first block: once the head block was dropped from the buffer, the
                // NEXT block is the snapshot's *second* block and was being nulled in place,
                // punching holes into every snapshot handed out before. Any block a snapshot
                // references must be copied before it is mutated.
                if (snapshot?.references(first) == true) {
                    first = first.copyOf()
                    blocks[0] = first
                }

                // Release the evicted line: keeping the reference pinned up to BLOCK_SIZE-1
                // dead lines (a multi-line stack trace can be hundreds of KB)
                val evicted = first[headSkip]

                if (evicted == null) {
                    // A slot without a line means the byte accounting drifted: stop evicting
                    // instead of walking over live rows
                    break
                }

                estimatedBytes -= estimatedLineBytes(evicted)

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
        Snapshot(blocks.toTypedArray(), headSkip, total, revision, sessionGeneration).also {
            snapshot = it
        }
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
            estimatedBytes = 0L
            // A cleared buffer starts a new session: the "N new lines" counter has to start
            // over as well, otherwise everything counted before the clear would look "new"
            sessionAppendedTotal = 0L
            sessionGeneration++
            revision++
            snapshot = null
        }
    }

    override suspend fun appendedTotal(): Long = mutex.withLock {
        // O(1): no snapshot, no scan
        sessionAppendedTotal
    }

    override suspend fun sessionGeneration(): Long = mutex.withLock { sessionGeneration }

    override suspend fun lastLog(): LogLine? = mutex.withLock {
        if (total == 0) null else blocks[blocks.size - 1][tailFill - 1]
    }

    private class Snapshot(
        private val blockRefs: Array<Array<LogLine?>>,
        private val headSkip: Int,
        override val size: Int,
        val revision: Long,
        override val sessionGeneration: Long,
    ) : AbstractList<LogLine>(), LogsSnapshot {

        /**
         * Whether this snapshot still reads [block] anywhere (used for copy-on-write).
         *
         * This used to check only blockRefs[0]: after the head block was evicted from the
         * buffer, the next block (blockRefs[1] of this snapshot) was mutated in place and the
         * snapshot's slots were nulled - reading it then threw IllegalStateException("unfilled
         * slot"), which froze the log list for good. A snapshot spans only a few dozen block
         * pointers, so an identity scan is cheap next to the mutation it protects.
         */
        fun references(block: Array<LogLine?>): Boolean {
            val refs = blockRefs

            if (refs.isEmpty()) return false

            // The two blocks the copy-on-write check asks about on the hot paths are the tail
            // block (every appended line: is the live snapshot still writing into it?) and the
            // head block (every eviction). Testing those two first turns the per-line check
            // from a scan over all ~400 block references of a 100k-line window into two
            // identity compares; anything else still scans the middle.
            if (refs[refs.size - 1] === block) return true
            if (refs[0] === block) return true
            // The block that becomes the new head after one eviction is the second most common
            // question while the buffer is full
            if (refs.size > 1 && refs[1] === block) return true

            for (index in 2 until refs.size - 1) {
                if (refs[index] === block) return true
            }

            return false
        }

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

        // Identity equality: every snapshot is immutable and uniquely identified by its
        // revision. AbstractList.equals compared all 10k lines element by element on every
        // MutableStateFlow write and every LogsState data-class equality check.
        override fun equals(other: Any?): Boolean = this === other

        override fun hashCode(): Int = System.identityHashCode(this)
    }

    /**
     * Rough heap cost of one [LogLine], in bytes.
     *
     * Deliberately on the generous side (it also reserves room for the formatted copy the list
     * mapper keeps for visible rows): over-estimating trims a little earlier, under-estimating
     * would let the OOM back in. ART strings use 2-byte chars for anything non-Latin-1, so
     * the character cost is taken as 2 bytes.
     */
    private fun estimatedLineBytes(line: LogLine): Long {
        var bytes = LINE_OBJECT_BYTES
        bytes += line.content.length * 2L
        bytes += line.tag.length * 2L
        bytes += line.uid.length * 2L
        bytes += line.pid.length * 2L
        bytes += line.tid.length * 2L
        bytes += (line.packageName?.length ?: 0) * 2L

        // Same instance unless a ShowLogValues replacement rewrote the content
        if (line.originalContent !== line.content) bytes += line.originalContent.length * 2L

        return bytes
    }

    private companion object {
        const val BLOCK_SIZE = 256

        /** Object header + the ten fields of a LogLine. */
        const val LINE_OBJECT_BYTES = 160L

        const val MIN_MEMORY_BUDGET_BYTES = 6L * 1024L * 1024L
        const val MAX_MEMORY_BUDGET_BYTES = 64L * 1024L * 1024L
    }
}
