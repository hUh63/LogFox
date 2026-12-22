package com.f0x1d.logfox.net.dns

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import timber.log.Timber
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Answers "which app sent this packet".
 *
 * The kernel already knows: `getConnectionOwnerUid` (API 29+) maps the socket tuple of a packet
 * we read from the tun device to the uid that owns it, and the package manager maps the uid to a
 * package. Everything else - an older platform, a missing permission, a socket that is already
 * gone - returns null, and the event is stored without an owner instead of with a guessed one.
 *
 * That lookup is a binder round trip (one for the uid, one for the package), and it used to run
 * inline in `DnsVpnService.handlePacket`, i.e. on the single thread that reads the tun device:
 * every query waited for the process that had sent it. It now runs on a bounded pool:
 *
 *  - [cachedOwner] is the only thing the tun thread calls: a plain map probe, no binder. A socket
 *    the cache already knows is attributed immediately, synchronously.
 *  - [requestOwner] hands an unknown socket to the pool. The result is cached and handed to the
 *    callbacks, which run on a pool thread and patch the row that was recorded with -1/null.
 *  - Requests for the same `address:port` that are already in flight are merged instead of
 *    stacked, so a burst of queries from one socket produces one lookup, not one per query.
 *  - The queue is bounded and *rejects* instead of blocking: a resolver storm degrades into
 *    "owner unknown", never into a stalled tun reader or an unbounded queue of binder calls.
 *  - Failures are cached too (short negative TTL), and a platform that cannot answer at all -
 *    an old Android, a missing manager, a `SecurityException` from a VPN we no longer own - is
 *    latched off so no socket is ever retried in a loop.
 */
class DnsAttribution(
    context: Context,
    private val virtualDnsAddress: InetAddress,
) {

    class Owner(val uid: Int, val packageName: String?)

    private class Entry(val owner: Owner?, val expiresAtMs: Long)

    private val appContext: Context = context.applicationContext

    private val connectivityManager: ConnectivityManager? = runCatching {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    /**
     * Bounded LRU, guarded by itself.
     *
     * The old `ConcurrentHashMap` cleared *everything* as soon as it held 512 entries - and it
     * was looked up with a plain `cache[key]`, which the compiler turns into a `get` on a
     * ConcurrentHashMap: the eviction threw away the hot entries (the sockets one app keeps
     * reusing) and every one of them went back to a binder round trip.
     */
    private val cache: LinkedHashMap<String, Entry> =
        object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
                size > MAX_CACHE_ENTRIES
        }

    /** uid -> package name. A uid maps to one package, so this never has to expire. */
    private val packageNames = ConcurrentHashMap<Int, String>()

    /** Callbacks waiting for the answer of a lookup, by socket key. Guarded by [pendingLock]. */
    private val pending = HashMap<String, MutableList<(Owner?) -> Unit>>()

    /** Never held while a callback runs: a callback is free to call back into anything. */
    private val pendingLock = Any()

    /**
     * "This platform can not tell us who owns a socket", latched on the first time it is proven
     * (no API, no manager, or a `SecurityException` from the kernel).
     *
     * Without the latch every single query from an unattributable socket would go back to the
     * binder once the negative cache entry expired - a steady stream of calls that can only fail.
     */
    @Volatile
    private var unavailable = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || connectivityManager == null

    /**
     * Two threads, a short queue, and a rejection handler that drops.
     *
     * The lookup is a binder call that mostly waits for another process, so one or two threads
     * are enough to keep the pipe full; what matters is that nothing here can grow without a
     * bound and that nothing here can ever block the caller.
     */
    private val executor = ThreadPoolExecutor(
        THREADS,
        THREADS,
        KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(MAX_QUEUED_REQUESTS),
        ThreadFactory { runnable ->
            Thread(runnable, "logfox-dns-attribution").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    /**
     * What the cache knows right now, without touching the binder: null when the socket was
     * never looked up, was looked up and found nothing, or its entry has expired.
     */
    fun cachedOwner(clientAddress: InetAddress, clientPort: Int): Owner? =
        cachedEntry(keyOf(clientAddress, clientPort))?.owner

    /**
     * Resolves the owner of `clientAddress:clientPort`, now if the cache knows it, otherwise on
     * the pool. [onResolved] is called exactly once per non-dropped request, on the calling
     * thread when the answer was cached and on a pool thread otherwise - never while a lock of
     * this class is held.
     *
     * A request the pool can not accept (queue full, or the pool already shut down) is dropped
     * and answered with null right away: the row keeps -1/null, which is the honest value.
     */
    fun requestOwner(clientAddress: InetAddress, clientPort: Int, onResolved: (Owner?) -> Unit) {
        val key = keyOf(clientAddress, clientPort)

        val cached = cachedEntry(key)

        if (cached != null) {
            onResolved(cached.owner)

            return
        }

        if (unavailable) {
            onResolved(null)

            return
        }

        val merged = synchronized(pendingLock) {
            val waiting = pending[key]

            if (waiting != null) {
                waiting.add(onResolved)

                true
            } else {
                pending[key] = mutableListOf(onResolved)

                false
            }
        }

        // Somebody is already resolving exactly this socket: the callback rides along with it
        if (merged) return

        try {
            executor.execute { resolve(key, clientAddress, clientPort) }
        } catch (e: RejectedExecutionException) {
            // Queue full or pool gone: drop the request, do not block the caller for it
            deliver(key, null)
        }
    }

    /**
     * Starts resolving `clientAddress:clientPort` without anybody waiting for the answer.
     *
     * The tun reader does this the moment a query leaves for an unknown socket: the lookup then
     * runs next to the upstream round trip instead of after it, so by the time the answer is
     * written back the cache usually already holds the owner and the event is stored attributed.
     */
    fun prefetchOwner(clientAddress: InetAddress, clientPort: Int) {
        requestOwner(clientAddress, clientPort) { }
    }

    /** Drops the caches and stops the resolver threads: the capture is going down. */
    fun close() {
        runCatching { executor.shutdownNow() }

        synchronized(cache) { cache.clear() }
        synchronized(pendingLock) { pending.clear() }

        packageNames.clear()
    }

    private fun keyOf(clientAddress: InetAddress, clientPort: Int): String =
        "${clientAddress.hostAddress ?: clientAddress}:$clientPort"

    /** The cached answer for [key], or null when there is none (or it is stale). */
    private fun cachedEntry(key: String): Entry? {
        val nowMs = System.nanoTime() / NANOS_PER_MS

        return synchronized(cache) {
            val entry = cache[key]

            when {
                entry == null -> null

                entry.expiresAtMs > nowMs -> entry

                else -> {
                    // Expired: drop it here, so an entry nobody refreshes does not keep a slot
                    // warm and the next lookup runs now instead of after its own expiry
                    cache.remove(key)

                    null
                }
            }
        }
    }

    /** Runs on a pool thread. */
    private fun resolve(key: String, clientAddress: InetAddress, clientPort: Int) {
        val owner = try {
            lookup(clientAddress, clientPort)
        } catch (e: Exception) {
            Timber.w(e, "DNS attribution: the lookup threw")

            null
        }

        val ttlMs = if (owner != null) CACHE_TTL_MS else NEGATIVE_CACHE_TTL_MS

        synchronized(cache) { cache[key] = Entry(owner, System.nanoTime() / NANOS_PER_MS + ttlMs) }

        deliver(key, owner)
    }

    /** Hands [owner] to everybody waiting on [key]; a callback that throws must not kill the rest. */
    private fun deliver(key: String, owner: Owner?) {
        val waiting = synchronized(pendingLock) { pending.remove(key) } ?: return

        waiting.forEach { callback ->
            runCatching { callback(owner) }
                .onFailure { Timber.w(it, "DNS attribution: a callback failed") }
        }
    }

    private fun lookup(clientAddress: InetAddress, clientPort: Int): Owner? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val manager = connectivityManager ?: return null

        val uid = try {
            manager.getConnectionOwnerUid(
                PROTOCOL_UDP,
                InetSocketAddress(clientAddress, clientPort),
                InetSocketAddress(virtualDnsAddress, DNS_PORT),
            )
        } catch (e: SecurityException) {
            // We are not (or no longer) the VPN that owns this traffic: every lookup from here
            // on would be refused the same way
            unavailable = true

            Timber.w(e, "DNS attribution: the kernel refused the lookup, attribution is off")

            return null
        } catch (e: Exception) {
            Timber.w(e, "DNS attribution: the lookup failed")

            return null
        }

        // Process.INVALID_UID: the socket is not (or no longer) associated with an app
        if (uid < 0) return null

        // getPackagesForUid is a binder call as well: cached per uid, it only runs once per app
        val packageName = packageNames[uid] ?: runCatching {
            appContext.packageManager.getPackagesForUid(uid)?.firstOrNull()
        }.getOrNull()?.also { name ->
            if (packageNames.size < MAX_PACKAGE_NAMES) packageNames[uid] = name
        }

        return Owner(uid, packageName)
    }

    private companion object {
        const val PROTOCOL_UDP = 17
        const val DNS_PORT = 53

        const val NANOS_PER_MS = 1_000_000L
        const val CACHE_TTL_MS = 3_000L
        const val NEGATIVE_CACHE_TTL_MS = 1_000L
        const val MAX_CACHE_ENTRIES = 512

        const val MAX_PACKAGE_NAMES = 256

        const val THREADS = 2
        const val KEEP_ALIVE_SECONDS = 30L
        const val MAX_QUEUED_REQUESTS = 64
    }
}
