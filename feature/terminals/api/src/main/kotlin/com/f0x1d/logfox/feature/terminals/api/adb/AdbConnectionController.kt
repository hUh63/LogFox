package com.f0x1d.logfox.feature.terminals.api.adb

import kotlinx.coroutines.flow.StateFlow

/** Snapshot of the wireless ADB link the [com.f0x1d.logfox.feature.terminals.api.base.TerminalType.Adb] backend runs on. */
data class AdbStatus(
    val host: String = "",
    val port: Int = 0,
    /** True once pairing (or a first successful connect) stored a usable host/port pair. */
    val paired: Boolean = false,
    val connected: Boolean = false,
    val lastError: String? = null,
    /**
     * Monotonic counters raised by the *events* (a successful pair / a successful connect).
     *
     * `paired` and `connected` are state: `paired` stays true for the whole time the saved
     * address is authorised, so a screen that reacts to "paired" by restarting its flow
     * restarts it forever (1.164 wireless ADB scroll/connect loop). A screen must react to a
     * counter change exactly once per event instead of watching the boolean state.
     */
    val pairCount: Long = 0L,
    val connectCount: Long = 0L,
)

/**
 * User-facing half of the wireless ADB backend.
 *
 * The setup screen lives in the `app` module, which may not see the (internal) implementation
 * inside `feature/terminals/impl`, so the contract is published here and bound in Hilt.
 */
interface AdbConnectionController {
    val status: StateFlow<AdbStatus>

    /**
     * Pairs with the phone's "Wireless debugging" pairing port (`_adb-tls-pairing._tcp`).
     * Saves the host key so the device stays authorized across restarts.
     */
    suspend fun pair(host: String, pairingPort: Int, code: String): Result<Unit>

    /**
     * Connects to the debugging port (`_adb-tls-connect._tcp`, 5555 after `adb tcpip 5555`)
     * and remembers host/port as the address [com.f0x1d.logfox.feature.terminals.api.base.TerminalType.Adb]
     * uses from then on.
     */
    suspend fun connect(host: String, port: Int): Result<Unit>

    /** Drops the connection. The saved address stays, so the next command reconnects. */
    suspend fun disconnect()

    /** Runs `echo ok` over the current connection; the shell answer is returned on success. */
    suspend fun probe(): Result<String>
}
