package com.f0x1d.logfox.feature.terminals.impl

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.terminals.api.adb.AdbConnectionController
import com.f0x1d.logfox.feature.terminals.api.adb.AdbStatus
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path.Companion.toPath
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the one wireless ADB connection the [AdbTerminal] backend runs on.
 *
 * Everything here talks to kadb, which is a blocking client (`Kadb.shell` waits on the socket
 * inside `runBlocking`), so every entry point is wrapped in `withContext(ioDispatcher)` and the
 * kadb socket timeouts - not a coroutine timeout - are what actually bound a dead connection.
 */
@Singleton
internal class AdbConnectionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : AdbConnectionController {

    private companion object {
        const val PREFS_NAME = "adb_terminal"
        const val KEY_HOST = "pref_adb_host"
        const val KEY_PORT = "pref_adb_port"
        const val KEY_PAIRED = "pref_adb_paired"

        const val KEY_STORE_DIR = "adb"
        const val KEY_STORE_FILE = "kadb_private_key.pem"

        /** Handshake plus the first shell call must finish inside this window. */
        const val SOCKET_TIMEOUT_MS = 8_000

        /** kadb's pairing socket has no timeout of its own, so reachability is checked first. */
        const val REACHABILITY_TIMEOUT_MS = 3_000

        const val PAIR_TIMEOUT_MS = 15_000L

        const val CONNECT_ATTEMPTS = 2

        const val PROBE_COMMAND = "echo ok"
        const val PROBE_ANSWER = "ok"

        const val NOT_CONFIGURED = "Wireless ADB is not configured: pair or connect first"
        const val EXIT_CODE_FAILURE = 1
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Serializes pair / connect / disconnect: one link, one state transition at a time. */
    private val connectMutex = Mutex()

    /**
     * Second lock, held only while a link is being built. The blocking [openStream] path cannot
     * take the coroutine [connectMutex], so this monitor is what keeps two threads from opening
     * two transports at once.
     */
    private val linkLock = Any()

    @Volatile
    private var kadb: Kadb? = null

    private val _status = MutableStateFlow(AdbStatus())
    override val status: StateFlow<AdbStatus> = _status.asStateFlow()

    init {
        // The default kadb keystore is in-memory, so a fresh process generated a new host key
        // and every restart needed the "Allow USB debugging?" dialog again. Keeping the PEM
        // under filesDir makes the authorization survive a restart.
        runCatching {
            KadbCert.configure(store = OkioFilePrivateKeyStore(keyStorePath()))
        }.onFailure { Timber.w(it, "Unable to use the persistent ADB key store") }

        _status.value = AdbStatus(
            host = savedHost(),
            port = savedPort(),
            paired = prefs.getBoolean(KEY_PAIRED, false),
        )
    }

    private fun keyStorePath() = (context.filesDir.absolutePath + "/" + KEY_STORE_DIR + "/" + KEY_STORE_FILE).toPath()

    private fun persist(host: String, port: Int) {
        prefs.edit()
            .putString(KEY_HOST, host)
            .putInt(KEY_PORT, port)
            .putBoolean(KEY_PAIRED, true)
            .apply()
    }

    fun savedHost(): String = prefs.getString(KEY_HOST, "").orEmpty().trim()

    fun savedPort(): Int = prefs.getInt(KEY_PORT, 0)

    /**
     * Non-interactive, non-blocking check behind `Terminal.isSupported()`: an address has to
     * be saved and a network has to be up. Nothing is dialled and no dialog is shown here.
     */
    fun isSupported(): Boolean = savedHost().isNotEmpty() && savedPort() > 0 && isNetworkAvailable()

    private fun isNetworkAvailable(): Boolean = try {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager?.activeNetwork
        val capabilities = network?.let { manager?.getNetworkCapabilities(it) }

        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: (network != null)
    } catch (throwable: Throwable) {
        // ACCESS_NETWORK_STATE is not part of the manifest, so the query can be refused. An
        // unknown network state must not hide a backend the user configured on purpose: the
        // real answer comes from the connect attempt.
        Timber.d(throwable, "Network state is not readable")
        true
    }

    /** True when a command can run: a live link, or a successful (re)connect to the saved address. */
    suspend fun ensureConnected(): Boolean {
        if (kadb?.connectionCheck() == true) return true

        val host = savedHost()
        val port = savedPort()
        if (host.isEmpty() || port <= 0) return false

        return connect(host, port).isSuccess
    }

    override suspend fun connect(host: String, port: Int): Result<Unit> = withContext(ioDispatcher) {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Host is empty"))
        if (port !in 1..65535) return@withContext Result.failure(IllegalArgumentException("Port $port is out of range"))

        connectMutex.withLock {
            var lastFailure: Throwable? = null

            // A stale transport (device rebooted, Wi-Fi re-associated, adbd restarted) fails the
            // first handshake and succeeds on the second one, so the whole connect is retried
            repeat(CONNECT_ATTEMPTS) { attempt ->
                val result = runCatching { connectLocked(trimmedHost, port) }

                if (result.isSuccess) {
                    persist(trimmedHost, port)
                    _status.value = AdbStatus(
                        host = trimmedHost,
                        port = port,
                        paired = true,
                        connected = true,
                    )
                    return@withLock Result.success(Unit)
                }

                lastFailure = result.exceptionOrNull()
                Timber.w(lastFailure, "ADB connect attempt %d failed", attempt + 1)
            }

            val message = lastFailure.readableMessage()
            _status.value = _status.value.copy(
                host = trimmedHost,
                port = port,
                connected = false,
                lastError = message,
            )

            Result.failure(IllegalStateException(message, lastFailure))
        }
    }

    private fun connectLocked(host: String, port: Int) {
        synchronized(linkLock) {
            closeLocked()

            val instance = Kadb.create(
                host = host,
                port = port,
                connectTimeout = SOCKET_TIMEOUT_MS,
                socketTimeout = SOCKET_TIMEOUT_MS,
            )

            try {
                // kadb connects lazily, the handshake runs on the first command. Doing it here
                // is what turns "pairing done but key not authorized" into a readable error
                // instead of an empty log list later.
                val response = instance.shell(PROBE_COMMAND)
                val answer = response.allOutput.trim()

                if (answer != PROBE_ANSWER) {
                    throw IllegalStateException(
                        response.errorOutput.trim().ifEmpty { "Unexpected shell answer: ${answer.take(120)}" },
                    )
                }

                kadb = instance
            } catch (throwable: Throwable) {
                runCatching { instance.close() }
                throw throwable
            }
        }
    }

    /**
     * Blocking connect used by [openStream], which cannot suspend (`Terminal.execute` is not a
     * suspend function). kadb is a blocking client anyway, so this only moves the wait to the
     * thread that would have blocked in the socket read regardless.
     */
    private fun connectBlocking(): Kadb? {
        kadb?.takeIf { it.connectionCheck() }?.let { return it }

        val host = savedHost()
        val port = savedPort()
        if (host.isEmpty() || port <= 0) return null

        return runCatching {
            connectLocked(host, port)
            persist(host, port)
            _status.value = AdbStatus(host = host, port = port, paired = true, connected = true)

            kadb
        }.getOrElse { throwable ->
            val message = throwable.readableMessage()
            Timber.w(throwable, "Background ADB connect failed")
            _status.value = AdbStatus(host = host, port = port, connected = false, lastError = message)

            null
        }
    }

    override suspend fun pair(host: String, pairingPort: Int, code: String): Result<Unit> =
        withContext(ioDispatcher) {
            val trimmedHost = host.trim()
            val pairingCode = code.trim()

            if (trimmedHost.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Host is empty"))
            if (pairingPort !in 1..65535) {
                return@withContext Result.failure(IllegalArgumentException("Pairing port $pairingPort is out of range"))
            }
            if (pairingCode.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Pairing code is empty"))
            }

            connectMutex.withLock {
                runCatching {
                    // kadb creates the pairing socket without a timeout, so an unreachable
                    // address would hang until the OS gives up. A bounded TCP probe answers
                    // that in 3 s.
                    probeTcp(trimmedHost, pairingPort)

                    withTimeoutOrNull(PAIR_TIMEOUT_MS) {
                        Kadb.pair(host = trimmedHost, port = pairingPort, pairingCode = pairingCode)
                    } ?: error("Pairing timed out after ${PAIR_TIMEOUT_MS / 1000} s")
                }.fold(
                    onSuccess = {
                        prefs.edit().putBoolean(KEY_PAIRED, true).apply()
                        _status.value = _status.value.copy(
                            host = trimmedHost,
                            paired = true,
                            lastError = null,
                        )

                        Result.success(Unit)
                    },
                    onFailure = { throwable ->
                        val message = throwable.readableMessage()
                        _status.value = _status.value.copy(lastError = message)

                        Result.failure(IllegalStateException(message, throwable))
                    },
                )
            }
        }

    private fun probeTcp(host: String, port: Int) {
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), REACHABILITY_TIMEOUT_MS)
            }
        }.onFailure { throwable ->
            throw IllegalStateException("Cannot reach $host:$port (${throwable.readableMessage()})", throwable)
        }
    }

    override suspend fun disconnect() = withContext(ioDispatcher) {
        connectMutex.withLock {
            closeLocked()
            _status.value = _status.value.copy(connected = false)
        }
    }

    override suspend fun probe(): Result<String> = withContext(ioDispatcher) {
        if (!ensureConnected()) {
            return@withContext Result.failure(IllegalStateException(NOT_CONFIGURED))
        }

        runCatching {
            val instance = kadb ?: error(NOT_CONFIGURED)
            val response = instance.shell(PROBE_COMMAND)

            if (response.exitCode != 0) {
                throw IllegalStateException(
                    response.errorOutput.trim().ifEmpty { "exit code ${response.exitCode}" },
                )
            }

            _status.value = _status.value.copy(connected = true, lastError = null)

            response.output.trim()
        }.onFailure { throwable ->
            _status.value = _status.value.copy(connected = false, lastError = throwable.readableMessage())
        }
    }

    private fun closeLocked() {
        synchronized(linkLock) {
            val instance = kadb
            kadb = null
            runCatching { instance?.close() }
        }
    }

    /** Runs one blocking shell command over the link; reconnects first when the link died. */
    suspend fun execute(command: String): TerminalResult = withContext(ioDispatcher) {
        if (!ensureConnected()) {
            return@withContext TerminalResult(exitCode = EXIT_CODE_FAILURE, errorOutput = NOT_CONFIGURED)
        }

        val instance = kadb
        if (instance == null) {
            return@withContext TerminalResult(exitCode = EXIT_CODE_FAILURE, errorOutput = NOT_CONFIGURED)
        }

        runCatching {
            val response = instance.shell(command)

            TerminalResult(
                exitCode = response.exitCode,
                output = response.output,
                errorOutput = response.errorOutput,
            )
        }.getOrElse { throwable ->
            Timber.w(throwable, "ADB shell command failed")
            releaseIfBroken(instance)

            TerminalResult(
                exitCode = EXIT_CODE_FAILURE,
                errorOutput = throwable.readableMessage(),
            )
        }
    }

    /**
     * Opens a raw legacy shell stream for a long running command (logcat, a dump).
     *
     * `shell:<cmd>` is the destination kadb itself uses when the device has no shell_v2, so the
     * bytes arriving on [com.flyfishxu.kadb.stream.AdbStream.source] are the plain stdout of the
     * process - exactly what the `TerminalProcess` contract expects. stderr is merged into it by
     * adbd on that (legacy) channel; stdin is not forwarded by a shell started this way.
     *
     * Connects first when the link is not up yet: `Terminal.execute` is the entry point every
     * collector starts with and it has no separate "connect" step.
     */
    fun openStream(command: String): TerminalProcess? {
        val instance = connectBlocking() ?: return null

        return runCatching {
            val stream = instance.open("shell:$command")
            val output = stream.source.inputStream()

            TerminalProcess(
                output = output,
                error = ByteArrayInputStream(ByteArray(0)),
                input = object : OutputStream() {
                    override fun write(b: Int) = Unit
                },
                destroy = {
                    // Closing the ADB stream is what closes the pipe: the reader thread in
                    // LoggingRepositoryImpl blocks in readLine() and only returns on EOF
                    runCatching { stream.close() }
                    runCatching { output.close() }
                },
            )
        }.getOrNull()
    }

    private fun releaseIfBroken(instance: Kadb) {
        if (instance.connectionCheck()) return

        if (kadb === instance) {
            kadb = null
            runCatching { instance.close() }
        }

        _status.value = _status.value.copy(connected = false)
    }
}

private fun Throwable?.readableMessage(): String =
    this?.message?.takeIf { it.isNotBlank() } ?: this?.javaClass?.simpleName ?: "Unknown error"
