package com.f0x1d.logfox.net.dns

import android.app.Notification
import android.net.VpnService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.f0x1d.logfox.core.context.makeActivityPendingIntent
import com.f0x1d.logfox.core.context.makeServicePendingIntent
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress

/**
 * DNS-only VPN: the tunnel is routed for exactly one address (the virtual resolver), so business
 * traffic never enters the tun device and only name lookups are seen.
 *
 * Every packet read from the tun becomes one [DnsEvent] in [eventStore]. A query is always
 * answered - with the upstream response when a resolver replied, with SERVFAIL when we could not
 * resolve it - because a silent drop would leave the calling app waiting for its own timeout.
 *
 * The reader thread never waits for a binder call. "Which app asked" comes from the kernel
 * (`getConnectionOwnerUid`), which is a round trip into system_server, so the row is recorded
 * first - with the owner when the LRU cache already knows the socket, with -1/null otherwise -
 * and the lookup runs on [DnsAttribution]'s own pool: when it comes back,
 * [DnsEventStore.updateAttribution] patches the row by its id. The list and `dns_events` see the
 * owner within one publish tick (<= 250 ms) of the record, typ. a few tens of ms after it, and
 * a query whose socket can not be attributed stays unattributed forever instead of making the
 * tun reader wait for a timeout.
 *
 * The service is `START_NOT_STICKY` on purpose: a capture restarted by the system after a kill
 * would run without the user knowing, and the tun descriptor is gone anyway.
 */
class DnsVpnService : VpnService() {

    // A VpnService is not one of the base classes @AndroidEntryPoint accepts, so the store is
    // pulled in through an entry point instead.
    private val eventStore: DnsEventStore by lazy {
        EntryPointAccessors.fromApplication(applicationContext, DnsEntryPoint::class.java).eventStore
    }

    private var tunInterface: ParcelFileDescriptor? = null

    private var tunInput: FileInputStream? = null

    private var tunOutput: FileOutputStream? = null

    private var readerThread: Thread? = null

    /** Written on the main thread, read on the tun reader and on the relay pool. */
    @Volatile
    private var relay: DnsRelay? = null

    /** Same: the relay callbacks hand their lookups to it. */
    @Volatile
    private var attribution: DnsAttribution? = null

    private val writeLock = Any()

    @Volatile
    private var capturing = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        ensureChannel()

        // startForegroundService() must be followed by startForeground() within 5 seconds on
        // every start, including the ones where this instance already exists and onCreate is not
        // called again - so it happens before the action is looked at, not after
        val foregroundStarted = runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
            .onFailure { Timber.e(it, "DNS capture could not enter the foreground") }
            .isSuccess

        if (intent?.action == ACTION_STOP) {
            // A stop that arrived while the tunnel was still being set up has to end it here
            startingFlow.value = false

            stopCapture()
            stopSelf()

            return START_NOT_STICKY
        }

        if (!foregroundStarted) {
            Timber.e("DNS capture: no foreground notification, stopping")

            // Otherwise the "starting" window would stay open forever: the screen would keep a
            // stop button that leads to a service which is already gone
            startingFlow.value = false

            stopSelf()

            return START_NOT_STICKY
        }

        if (!capturing) startCapture()

        // The start is synchronous: from here on `running` reflects the real state, the
        // "starting" window `stop()` had to bridge is over
        startingFlow.value = false

        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Timber.i("DNS capture: permission revoked, closing the tunnel")

        stopCapture()
        stopSelf()

        super.onRevoke()
    }

    override fun onDestroy() {
        // A service that is destroyed mid-start must not leave the "starting" window open
        startingFlow.value = false

        stopCapture()

        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }

        super.onDestroy()
    }

    private fun startCapture() {
        if (tunInterface != null) return

        val dnsAddress = VIRTUAL_DNS_ADDRESS
        if (dnsAddress == null) {
            Timber.e("DNS capture: the virtual resolver address is unusable")

            stopCapture()
            stopSelf()

            return
        }

        val builder = Builder()
            .setSession(SESSION_NAME)
            .addAddress(VIRTUAL_ADDRESS, ADDRESS_PREFIX)
            .addDnsServer(VIRTUAL_DNS)
            // One route, one address: anything that is not a DNS query never reaches us
            .addRoute(VIRTUAL_DNS, ADDRESS_PREFIX)
            .setMtu(MTU)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // A DNS-only tunnel is not a metered connection the user pays for
            runCatching { builder.setMetered(false) }
        }

        // LogFox itself must stay outside of the tunnel it just opened, otherwise its own
        // lookups (and the upstream queries of the relay) would come straight back
        runCatching { builder.addDisallowedApplication(packageName) }
            .onFailure { Timber.w(it, "DNS capture: could not exclude LogFox from the tunnel") }

        val descriptor = runCatching { builder.establish() }
            .onFailure { Timber.e(it, "DNS capture: establish() threw") }
            .getOrNull()

        if (descriptor == null) {
            Timber.e("DNS capture: the VPN could not be established")

            stopCapture()
            stopSelf()

            return
        }

        tunInterface = descriptor
        tunInput = FileInputStream(descriptor.fileDescriptor)
        tunOutput = FileOutputStream(descriptor.fileDescriptor)
        relay = DnsRelay(this, dnsAddress) { socket -> protect(socket) }
        attribution = DnsAttribution(this, dnsAddress)

        capturing = true
        runningFlow.value = true

        readerThread = Thread({ readLoop() }, "logfox-dns-tun").also { it.start() }
    }

    private fun readLoop() {
        val input = tunInput ?: return
        val buffer = ByteArray(MAX_PACKET_SIZE)

        try {
            while (capturing) {
                val read = try {
                    input.read(buffer)
                } catch (e: IOException) {
                    // Closing the descriptor is how the loop is stopped, so this is expected then
                    if (capturing) Timber.w(e, "DNS capture: tun read failed")

                    break
                }

                if (read <= 0) {
                    if (!capturing) break

                    continue
                }

                handlePacket(buffer, read)
            }
        } catch (e: Exception) {
            Timber.e(e, "DNS capture: the tun reader stopped unexpectedly")
        }
    }

    private fun handlePacket(buffer: ByteArray, length: Int) {
        val datagram = Ipv4.parseUdp(buffer, length) ?: return
        if (datagram.destinationPort != DNS_PORT) return

        val query = DnsCodec.parseQuery(datagram.payload)
        if (query == null) {
            // Unreadable (or not a) query: still answer, so the caller does not wait for its
            // own timeout, but there is nothing worth recording
            answerWithServFail(datagram)

            return
        }

        val activeRelay = relay
        if (activeRelay == null) {
            answerWithServFail(datagram)

            return
        }

        val startedAtNs = System.nanoTime()
        val timestamp = System.currentTimeMillis()
        val classification = DomainVendorDb.classify(query.question.qname)

        // Four bytes, but done once so the relay callback and the lookup share the instance
        val clientAddress = runCatching { InetAddress.getByAddress(datagram.sourceAddress) }.getOrNull()

        // A socket the cache already knows is attributed without a binder call. Anything else
        // starts a lookup now - in parallel with the upstream round trip - instead of waiting
        // for one here: this is the thread that reads the tunnel, it must never block on
        // system_server
        val knownOwner = clientAddress?.let { address -> cachedOwner(address, datagram.sourcePort) }

        if (knownOwner == null && clientAddress != null) {
            attribution?.prefetchOwner(clientAddress, datagram.sourcePort)
        }

        activeRelay.submit(query.bytes, query.id) { response ->
            val elapsedMs = (System.nanoTime() - startedAtNs) / NANOS_PER_MS
            val parsed = response?.let { DnsCodec.parseResponse(it) }

            val answer = if (response != null && parsed != null) {
                response
            } else {
                DnsCodec.buildServFailResponse(query.bytes)
            }

            if (answer != null) writeToTun(answer, datagram)

            // The lookup may have finished while the upstream was thinking: take whatever the
            // cache holds now, so the row is born attributed whenever possible
            val owner = knownOwner ?: clientAddress?.let { address -> cachedOwner(address, datagram.sourcePort) }

            val eventId = eventStore.add(
                DnsEvent(
                    timestamp = timestamp,
                    qname = query.question.qname,
                    qtype = query.question.qtype,
                    rcode = parsed?.rcode ?: DnsCodec.RCODE_SERVFAIL,
                    ips = parsed?.addresses.orEmpty(),
                    cname = parsed?.cname,
                    ttl = parsed?.ttl ?: 0,
                    elapsedMs = elapsedMs,
                    uid = owner?.uid ?: UNKNOWN_UID,
                    packageName = owner?.packageName,
                    vendor = classification.vendor,
                    category = classification.category,
                ),
            )

            if (owner != null || clientAddress == null) return@submit

            // Still unknown: the row is in the buffer with -1/null and the answer to the lookup
            // patches it by id (a row that is already gone - ring wrapped, list cleared - is
            // ignored there). A request that can not be queued answers null at once, which is
            // the ownership we already have, so nothing is retried in a loop
            attribution?.requestOwner(clientAddress, datagram.sourcePort) { resolved ->
                eventStore.updateAttribution(
                    eventId,
                    resolved?.uid ?: UNKNOWN_UID,
                    resolved?.packageName,
                )
            }
        }
    }

    /**
     * Attribution is best effort: no owner means -1/null, never a guess.
     *
     * A cache probe only - the binder call lives on [DnsAttribution]'s pool.
     */
    private fun cachedOwner(clientAddress: InetAddress, clientPort: Int): DnsAttribution.Owner? = runCatching {
        attribution?.cachedOwner(clientAddress, clientPort)
    }.getOrNull()

    private fun answerWithServFail(datagram: Ipv4.UdpDatagram) {
        val answer = DnsCodec.buildServFailResponse(datagram.payload) ?: return

        writeToTun(answer, datagram)
    }

    private fun writeToTun(dnsAnswer: ByteArray, datagram: Ipv4.UdpDatagram) {
        if (dnsAnswer.isEmpty()) return

        val packet = Ipv4.buildUdpResponse(
            sourceAddress = VIRTUAL_DNS_BYTES,
            sourcePort = DNS_PORT,
            destinationAddress = datagram.sourceAddress,
            destinationPort = datagram.sourcePort,
            payload = dnsAnswer,
        )

        val output = tunOutput
        if (output == null || !capturing) return

        // Answers arrive on several relay threads: one packet must never interleave with another
        synchronized(writeLock) {
            runCatching { output.write(packet) }
                .onFailure { if (capturing) Timber.w(it, "DNS capture: tun write failed") }
        }
    }

    private fun stopCapture() {
        capturing = false
        runningFlow.value = false

        // Closing the descriptor is what wakes up the blocked read() on the reader thread
        val descriptor = tunInterface
        tunInterface = null
        runCatching { descriptor?.close() }

        val thread = readerThread
        readerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(READER_JOIN_TIMEOUT_MS) }
        }

        runCatching { tunInput?.close() }
        tunInput = null

        synchronized(writeLock) {
            runCatching { tunOutput?.close() }
            tunOutput = null
        }

        runCatching { relay?.close() }
        relay = null

        // Stops the resolver threads as well: a lookup that was still queued has nobody left to
        // patch, and its row stays at -1/null - the capture it belonged to is over
        attribution?.close()
        attribution = null
    }

    private fun ensureChannel() {
        runCatching {
            NotificationManagerCompat.from(this).createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(getString(Strings.dns_capture_channel))
                    .setShowBadge(false)
                    .setLightsEnabled(false)
                    .setVibrationEnabled(false)
                    .setSound(null, null)
                    .build(),
            )
        }.onFailure { Timber.w(it, "DNS capture: could not create the notification channel") }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(Strings.dns_capture_notification_title))
            .setContentText(getString(Strings.dns_capture_notification_text))
            .setSmallIcon(Icons.ic_logfox)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(makeActivityPendingIntent<DnsCaptureActivity>(OPEN_CAPTURE_INTENT_ID) { })
            .addAction(
                Icons.ic_clear,
                getString(Strings.dns_capture_stop),
                makeServicePendingIntent<DnsVpnService>(STOP_INTENT_ID) { action = ACTION_STOP },
            )
            .build()

    companion object {
        const val ACTION_STOP = "com.f0x1d.logfox.net.dns.STOP"

        const val VIRTUAL_ADDRESS = "10.111.222.1"
        const val VIRTUAL_DNS = "10.111.222.2"

        private const val SESSION_NAME = "LogFox DNS"
        private const val ADDRESS_PREFIX = 32
        private const val MTU = 1500
        private const val DNS_PORT = 53

        private const val CHANNEL_ID = "dns_capture"
        private const val NOTIFICATION_ID = 8766
        private const val STOP_INTENT_ID = 8767
        private const val OPEN_CAPTURE_INTENT_ID = 8768

        private const val MAX_PACKET_SIZE = 32767
        private const val READER_JOIN_TIMEOUT_MS = 500L
        private const val UNKNOWN_UID = -1
        private const val NANOS_PER_MS = 1_000_000L

        private val VIRTUAL_DNS_BYTES: ByteArray =
            Ipv4.parseAddress(VIRTUAL_DNS) ?: byteArrayOf(10, 111, 222.toByte(), 2)

        private val VIRTUAL_DNS_ADDRESS: InetAddress? = runCatching {
            InetAddress.getByAddress(VIRTUAL_DNS_BYTES)
        }.getOrNull()

        /**
         * True between `startForegroundService` and the moment `onStartCommand` handled it.
         *
         * `stop()` used to return early whenever [running] was still false, which is exactly the
         * window in which the tunnel is being built: tapping stop during it did nothing and the
         * capture came up anyway.
         *
         * Exposed as a flow (it was an `AtomicBoolean`): the screen needs the same window to
         * keep its stop button usable while the tunnel comes up, and a `StateFlow` is a plain
         * volatile value to the writers here - `value = true/false` is atomic and visible.
         */
        private val startingFlow = MutableStateFlow(false)

        /** True while a start was requested and the tunnel is not up (or failed) yet. */
        val starting: StateFlow<Boolean> = startingFlow.asStateFlow()

        private val runningFlow = MutableStateFlow(false)

        /** True while a capture is actually running (the tunnel is up and the reader is alive). */
        val running: StateFlow<Boolean> = runningFlow.asStateFlow()

        /** Called after `VpnService.prepare()` returned null, i.e. consent is already granted. */
        fun start(context: Context) {
            startingFlow.value = true

            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, DnsVpnService::class.java))
            }.onFailure {
                startingFlow.value = false

                throw it
            }
        }

        fun stop(context: Context) {
            // Nothing to stop: starting the service just to tell it to stop would flash the
            // notification for a capture that is not running. A capture that is still starting
            // counts as running - see [starting]
            if (!runningFlow.value && !startingFlow.value) return

            startingFlow.value = false

            runCatching {
                context.startService(Intent(context, DnsVpnService::class.java).setAction(ACTION_STOP))
            }.onFailure { Timber.w(it, "DNS capture: could not ask the service to stop") }
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
private interface DnsEntryPoint {
    val eventStore: DnsEventStore
}
