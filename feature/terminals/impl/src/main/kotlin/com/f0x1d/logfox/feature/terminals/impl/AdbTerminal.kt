package com.f0x1d.logfox.feature.terminals.impl

import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.base.TerminalType
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shell over Wi-Fi ADB (no root, no Shizuku).
 *
 * The connection itself is owned by [AdbConnectionManager]; this class is only the [Terminal]
 * adapter so that every feature that already runs through a terminal - log collection, `--pid`,
 * crash/dmesg dumps, the virtual display, uiautomator dumps, the HTTP proxy settings and MCP -
 * gets the ADB backend for free.
 */
@Singleton
internal class AdbTerminal @Inject constructor(
    private val connectionManager: AdbConnectionManager,
) : Terminal {

    override val type = TerminalType.Adb
    override val title = R.string.terminal_adb

    /** Non-interactive: a saved address plus a network. Never dials, never shows a dialog. */
    override suspend fun isSupported(): Boolean = connectionManager.isSupported()

    /**
     * Interactive variant: connects (or reconnects) to the saved address. Returns false when
     * no address was ever paired/connected, which is what tells the settings screen to send the
     * user to the wireless ADB setup page instead of selecting a backend that cannot work.
     */
    override suspend fun ensureAccess(): Boolean = connectionManager.ensureConnected()

    override suspend fun executeNow(vararg command: String): TerminalResult =
        connectionManager.execute(adbShellCommand(command))

    /**
     * Streams a long running command (logcat, a dump) through a raw shell stream. Returns null
     * when there is no live link yet: the caller starts the link through [ensureAccess], so a
     * missing stream here means "not connected", not "unsupported".
     */
    override fun execute(vararg command: String): TerminalProcess? =
        connectionManager.openStream(adbShellCommand(command))

    override suspend fun exit() = connectionManager.disconnect()
}

/**
 * Joins an argument vector into one shell command line, quoting every argument the way
 * `adb_utils.cpp::escape_arg()` does.
 *
 * A shell backend needs one string, and unquoted arguments were split by the remote shell:
 * `-T "01-01 00:00:00.000"` (logcat) and the multi-line `sh -c '...'` scripts of the dumps only
 * survive when every argument is quoted and embedded single quotes are escaped.
 */
internal fun adbShellCommand(command: Array<out String>): String =
    command.filter { it.isNotEmpty() }.joinToString(" ") { argument ->
        "'" + argument.replace("'", "'\\''") + "'"
    }
