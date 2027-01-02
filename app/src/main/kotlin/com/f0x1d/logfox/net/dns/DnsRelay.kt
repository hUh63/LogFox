package com.f0x1d.logfox.net.dns

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Forwards the queries read from the tunnel to the upstream resolvers of the real network.
 *
 * A single [DatagramSocket] per attempt, `protect()`ed first: without it the socket would be
 * routed back into our own tunnel and the query would either loop or die. Concurrency is bounded
 * - a resolver storm must degrade into SERVFAIL answers, not into hundreds of blocked threads.
 */
class DnsRelay(
    context: Context,
    private val virtualDnsAddress: InetAddress,
    private val protect: (DatagramSocket) -> Boolean,
) {

    private val connectivityManager: ConnectivityManager? = runCatching {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    private val executor = Executors.newFixedThreadPool(
        THREADS,
        ThreadFactory { runnable -> Thread(runnable, "logfox-dns-relay").apply { isDaemon = true } },
    )

    private val inFlight = AtomicInteger(0)

    /**
     * The receive buffer of each pool thread, allocated the first time that thread answers a
     * query. `MAX_RESPONSE_SIZE` bytes per query was pure garbage: every query allocated 12 KB
     * and nothing but the answer kept a reference to it.
     */
    private val receiveBuffer: ThreadLocal<ByteArray> =
        ThreadLocal.withInitial<ByteArray> { ByteArray(MAX_RESPONSE_SIZE) }

    @Volatile
    private var upstreams: List<InetSocketAddress> = DEFAULT_UPSTREAMS

    private var callbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshUpstreams()

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refreshUpstreams()
    }

    init {
        refreshUpstreams()

        val manager = connectivityManager
        if (manager != null) {
            callbackRegistered = runCatching { manager.registerDefaultNetworkCallback(networkCallback) }
                .onFailure { Timber.w(it, "cannot watch the network for DNS server changes") }
                .isSuccess
        }
    }

    /**
     * Resolves [query] (whose transaction id is [txid]) and hands the raw response to [onResult],
     * or null when every upstream failed.
     *
     * [onResult] runs on a relay thread, except when the request is refused outright (more than
     * [MAX_IN_FLIGHT] in flight, or the pool is gone): then it is called with null on the calling
     * thread, so the caller is never left waiting for an answer that will not come.
     */
    fun submit(query: ByteArray, txid: Int, onResult: (ByteArray?) -> Unit) {
        if (inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
            inFlight.decrementAndGet()

            onResult(null)

            return
        }

        try {
            executor.execute {
                val response = try {
                    resolve(query, txid)
                } catch (e: Exception) {
                    Timber.w(e, "DNS relay failed")

                    null
                }

                inFlight.decrementAndGet()

                onResult(response)
            }
        } catch (e: RejectedExecutionException) {
            Timber.w(e, "DNS relay is shut down")

            inFlight.decrementAndGet()

            onResult(null)
        }
    }

    fun close() {
        if (callbackRegistered) {
            callbackRegistered = false

            runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        }

        executor.shutdownNow()
    }

    private fun resolve(query: ByteArray, txid: Int): ByteArray? {
        // One 12 KB buffer per pool thread instead of one per query: a resolver storm allocated
        // and threw away megabytes a second that nothing kept. It is only ever used inside this
        // method on the thread that owns it, and the result is copied out of it
        val buffer: ByteArray = receiveBuffer.get()!!

        for (upstream in upstreams) {
            val response = tryUpstream(upstream, query, txid, buffer)
            if (response != null) return response
        }

        return null
    }

    private fun tryUpstream(
        upstream: InetSocketAddress,
        query: ByteArray,
        txid: Int,
        buffer: ByteArray,
    ): ByteArray? {
        var socket: DatagramSocket? = null

        try {
            val datagramSocket = DatagramSocket()
            socket = datagramSocket

            // The socket has to be excluded from the tunnel before the first send
            if (!runCatching { protect(datagramSocket) }.getOrDefault(false)) {
                Timber.w("could not protect the upstream socket, skipping %s", upstream)

                return null
            }

            datagramSocket.send(DatagramPacket(query, query.size, upstream))

            val deadlineNs = System.nanoTime() + UPSTREAM_TIMEOUT_MS * NANOS_PER_MS
            var result: ByteArray? = null

            while (result == null) {
                val remainingMs = (deadlineNs - System.nanoTime()) / NANOS_PER_MS
                if (remainingMs <= 0) break

                datagramSocket.soTimeout = remainingMs.coerceIn(1L, UPSTREAM_TIMEOUT_MS).toInt()

                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    datagramSocket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    break
                }

                if (packet.length < DnsCodec.HEADER_SIZE) continue

                // A datagram that filled the whole receive buffer was cut off by the socket:
                // handing a truncated answer on would make the client parse garbage. Dropping it
                // leaves the client its own retry (TCP, or the next upstream).
                //
                // `break`, not `continue`: this upstream answered, just not with something we can
                // use. Waiting out the rest of its timeout for a second datagram that is not
                // coming would add up to UPSTREAM_TIMEOUT_MS to every query to it, while the next
                // upstream is one send away
                if (packet.length >= buffer.size) {
                    Timber.w("upstream %s answered with a truncated datagram", upstream)

                    break
                }

                // A late answer to an earlier query on a reused port must not be passed on
                if (DnsCodec.readTxid(buffer, packet.length) != txid) continue

                result = buffer.copyOfRange(0, packet.length)
            }

            return result
        } catch (e: Exception) {
            Timber.w(e, "upstream %s failed", upstream)

            return null
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Prefers the resolvers of the underlying (non-VPN) network. Without the VPN filter the list
     * would point at our own tunnel address as soon as the tunnel becomes the default network,
     * and every query would be relayed to itself.
     */
    private fun refreshUpstreams() {
        val manager = connectivityManager ?: return

        // `allNetworks` is deprecated since API 31 in favour of a permanent NetworkCallback,
        // but this is a point-in-time refresh of the relay's upstream set, not an observation
        // task: a persistent callback would keep a receiver alive for the relay's whole life
        // to save one enumeration per refresh tick.
        @Suppress("DEPRECATION")
        val discovered = runCatching {
            manager.allNetworks
                .asSequence()
                .filter { network ->
                    val capabilities = manager.getNetworkCapabilities(network) ?: return@filter false

                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
                .mapNotNull { network -> runCatching { manager.getLinkProperties(network) }.getOrNull() }
                .flatMap { properties -> properties.dnsServers.asSequence() }
                .filter { address -> !address.isLoopbackAddress && address != virtualDnsAddress }
                .distinct()
                .take(MAX_UPSTREAMS)
                .toList()
        }.onFailure {
            Timber.w(it, "cannot read the DNS servers of the underlying network")
        }.getOrNull().orEmpty()

        upstreams = if (discovered.isEmpty()) {
            DEFAULT_UPSTREAMS
        } else {
            discovered.map { address -> InetSocketAddress(address, DNS_PORT) }
        }
    }

    private companion object {
        const val THREADS = 4
        const val MAX_IN_FLIGHT = 16
        const val MAX_UPSTREAMS = 2

        const val DNS_PORT = 53
        const val UPSTREAM_TIMEOUT_MS = 1500L
        const val NANOS_PER_MS = 1_000_000L
        /**
         * The 4096 byte buffer cut off every answer that used to be answered over TCP instead:
         * the truncated datagram failed to parse and the client got a SERVFAIL for a query that
         * had in fact been resolved. 12320 is the largest DNS message that fits a 1280 byte IPv6
         * MTU without fragmentation.
         */
        const val MAX_RESPONSE_SIZE = 12320

        /** Last resort when the network reports no resolver at all. */
        val DEFAULT_UPSTREAMS: List<InetSocketAddress> = runCatching {
            listOf("223.5.5.5", "1.1.1.1").mapNotNull { text ->
                Ipv4.parseAddress(text)?.let { bytes ->
                    InetSocketAddress(InetAddress.getByAddress(bytes), DNS_PORT)
                }
            }
        }.getOrDefault(emptyList())
    }
}
