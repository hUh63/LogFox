package com.f0x1d.logfox.net.proxy

import com.f0x1d.logfox.net.dns.DnsCategory
import com.f0x1d.logfox.net.dns.DomainVendorDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory ring buffer of captured transactions.
 *
 * The proxy must never grow the process: bodies are not stored (the server only hands over a
 * bounded text preview), the list itself is capped at [MAX_TRANSACTIONS], and the previews of
 * the oldest entries are dropped once their combined size passes [MAX_TOTAL_PREVIEW_CHARS] -
 * a session that downloads 1000 text files of 32 KB each would otherwise pin ~64 MB of heap in
 * a list the user scrolls away from after a second.
 *
 * The UI reads [transactions] (newest first, throttled to one emission per
 * [PUBLISH_INTERVAL_MS] so a busy proxy does not call `notifyDataSetChanged()` per chunk),
 * everything else reads [snapshot] (chronological, immutable copy).
 */
@Singleton
class HttpTransactionStore @Inject constructor() {

    companion object {
        /** Rows kept before the oldest one is dropped. */
        const val MAX_TRANSACTIONS = 1000

        /** Characters kept per body preview (the server already stops at 64 KB of bytes). */
        const val MAX_PREVIEW_CHARS = 32 * 1024

        /** Combined budget of all body previews in the store. */
        private const val MAX_TOTAL_PREVIEW_CHARS = 4L * 1024 * 1024

        private const val PUBLISH_INTERVAL_MS = 200L
    }

    private val lock = Any()

    /** Oldest first, so the ring buffer drops the head. */
    private val entries = ArrayDeque<HttpTransaction>()

    private val nextId = AtomicLong(1L)

    private var previewChars = 0L

    // A plain scope instead of an injected one: the store outlives every collector (it is a
    // Hilt singleton) and the flush coroutine does nothing but wait a few milliseconds
    private val publishScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val publishPending = AtomicBoolean(false)

    private val _transactions = MutableStateFlow<List<HttpTransaction>>(emptyList())

    /** Newest first - what the UI list shows. */
    val transactions: StateFlow<List<HttpTransaction>> = _transactions.asStateFlow()

    /**
     * Stores [transaction] and returns the stored copy (its id is assigned here, an id of `0`
     * means "not stored yet"). An oversized preview is cut to [MAX_PREVIEW_CHARS].
     */
    fun add(transaction: HttpTransaction): HttpTransaction {
        val normalized = normalize(classify(transaction))

        val stored = synchronized(lock) {
            val withId = if (normalized.id > 0) normalized else normalized.copy(id = nextId.getAndIncrement())

            entries.addLast(withId)
            previewChars += withId.bodyPreview?.length?.toLong() ?: 0L

            while (entries.size > MAX_TRANSACTIONS) {
                val removed = entries.removeFirst()
                previewChars -= removed.bodyPreview?.length?.toLong() ?: 0L
            }

            dropOldPreviewsLocked()

            withId
        }

        schedulePublish()

        return stored
    }

    /**
     * Stamps the host's vendor classification onto the row, once, the moment it is stored.
     *
     * The lookup is a suffix match over a few dozen rules (no I/O), it runs on the thread that
     * already parses the exchange, and it is guarded: a broken database must not lose a
     * transaction. A row that already carries a classification - the caller set one, or it is a
     * copy of a stored row - is never re-matched, and a host that matches nothing stays
     * `NORMAL`/null, which is exactly the default.
     */
    private fun classify(transaction: HttpTransaction): HttpTransaction {
        if (transaction.host.isEmpty()) return transaction

        if (transaction.category != DnsCategory.NORMAL || transaction.vendor != null) return transaction

        val classification = runCatching { DomainVendorDb.classify(transaction.host) }.getOrNull()
            ?: return transaction

        if (classification.category == DnsCategory.NORMAL && classification.vendor == null) {
            return transaction
        }

        return transaction.copy(
            category = classification.category,
            vendor = classification.vendor,
        )
    }

    /** Drops every captured transaction. The id counter keeps going, ids are never reused. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            previewChars = 0L
        }

        _transactions.value = emptyList()
    }

    /** Chronological (oldest first) copy for the MCP tool. */
    fun snapshot(): List<HttpTransaction> = synchronized(lock) { entries.toList() }

    fun count(): Int = synchronized(lock) { entries.size }

    private fun normalize(transaction: HttpTransaction): HttpTransaction {
        val preview = transaction.bodyPreview ?: return transaction

        if (preview.length <= MAX_PREVIEW_CHARS) return transaction

        return transaction.copy(
            bodyPreview = preview.take(MAX_PREVIEW_CHARS),
            bodyTruncated = true,
        )
    }

    /**
     * Drops the preview of the oldest entries until the combined preview budget is met again.
     * Must be called while holding [lock].
     */
    private fun dropOldPreviewsLocked() {
        if (previewChars <= MAX_TOTAL_PREVIEW_CHARS) return

        val list = ArrayList(entries)
        var changed = false

        for (index in list.indices) {
            if (previewChars <= MAX_TOTAL_PREVIEW_CHARS) break

            val entry = list[index]
            val preview = entry.bodyPreview ?: continue

            previewChars -= preview.length
            list[index] = entry.copy(bodyPreview = null, bodyTruncated = true)
            changed = true
        }

        if (changed) {
            entries.clear()
            entries.addAll(list)
        }
    }

    private fun schedulePublish() {
        if (!publishPending.compareAndSet(false, true)) return

        publishScope.launch {
            delay(PUBLISH_INTERVAL_MS)

            publishPending.set(false)

            runCatching { publish() }
                .onFailure { Timber.w(it, "failed to publish the captured transactions") }
        }
    }

    private fun publish() {
        val list = synchronized(lock) { entries.toList().asReversed() }

        _transactions.value = list
    }
}
