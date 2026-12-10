package com.f0x1d.logfox.core.recycler.adapter

/**
 * A row list that can describe *how* it changed since a revision.
 *
 * The log list is an append/evict window: every refresh a few rows appear at the tail and a few
 * disappear from the head. Handing the whole list to the adapter meant copying every row into the
 * adapter's own array on every tick - pure memory traffic that grows with the buffer, twice per
 * tick (the mapper built a new list, then the adapter copied it again). Describing the change
 * instead lets the adapter move only the rows that actually moved.
 *
 * Implementations must keep [revision] monotonic and must be able to answer [changeSince] for at
 * least the last few revisions; returning null is always safe (the adapter then does a full
 * rebuild, which is exactly what it used to do on every tick).
 */
interface IncrementalRows<out T> {
    /** Increases by one per structural change; equal values mean "the same rows". */
    val revision: Long

    val size: Int

    operator fun get(index: Int): T

    /**
     * The net change between [fromRevision] and [revision], or `null` when it cannot be
     * described (unknown revision, or a reset happened in between).
     */
    fun changeSince(fromRevision: Long): RowsChange?
}

/**
 * Net change of a row window: how many rows left the head, how many left the tail and how many
 * were appended. Equivalent to "remove [removedHead] from the front, remove [removedTail] from
 * the back, append [insertedTail] rows from the tail of the new list".
 */
data class RowsChange(
    val removedHead: Int,
    val removedTail: Int,
    val insertedTail: Int,
) {
    val isEmpty: Boolean
        get() = removedHead == 0 && removedTail == 0 && insertedTail == 0
}
