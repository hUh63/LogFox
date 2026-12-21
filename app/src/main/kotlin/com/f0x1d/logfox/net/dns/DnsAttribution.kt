package com.f0x1d.logfox.net.dns

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Answers "which app sent this packet".
 *
 * The kernel already knows: `getConnectionOwnerUid` (API 29+) maps the socket tuple of a packet
 * we read from the tun device to the uid that owns it, and the package manager maps the uid to a
 * package. Everything else - an older platform, a missing permission, a socket that is already
 * gone - returns null, and the event is stored without an owner instead of with a guessed one.
 *
 * The lookup is a binder round trip, so results (including failures) are cached for a moment.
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

    private val cache = ConcurrentHashMap<String, Entry>()

    fun ownerOf(clientAddress: InetAddress, clientPort: Int): Owner? {
        val key = "${clientAddress.hostAddress ?: clientAddress}:$clientPort"
        val nowMs = System.nanoTime() / NANOS_PER_MS

        val cached = cache[key]
        if (cached != null && cached.expiresAtMs > nowMs) return cached.owner

        val owner = lookup(clientAddress, clientPort)

        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()

        val ttlMs = if (owner != null) CACHE_TTL_MS else NEGATIVE_CACHE_TTL_MS
        cache[key] = Entry(owner, nowMs + ttlMs)

        return owner
    }

    fun clear() {
        cache.clear()
    }

    private fun lookup(clientAddress: InetAddress, clientPort: Int): Owner? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val manager = connectivityManager ?: return null

        val uid = runCatching {
            manager.getConnectionOwnerUid(
                PROTOCOL_UDP,
                InetSocketAddress(clientAddress, clientPort),
                InetSocketAddress(virtualDnsAddress, DNS_PORT),
            )
        }.getOrNull() ?: return null

        // Process.INVALID_UID: the socket is not (or no longer) associated with an app
        if (uid < 0) return null

        val packageName = runCatching {
            appContext.packageManager.getPackagesForUid(uid)?.firstOrNull()
        }.getOrNull()

        return Owner(uid, packageName)
    }

    private companion object {
        const val PROTOCOL_UDP = 17
        const val DNS_PORT = 53

        const val NANOS_PER_MS = 1_000_000L
        const val CACHE_TTL_MS = 3_000L
        const val NEGATIVE_CACHE_TTL_MS = 1_000L
        const val MAX_CACHE_ENTRIES = 512
    }
}
