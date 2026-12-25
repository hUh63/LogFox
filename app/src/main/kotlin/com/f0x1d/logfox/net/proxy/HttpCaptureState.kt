package com.f0x1d.logfox.net.proxy

import android.content.Context
import androidx.preference.PreferenceManager
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the proxy capture is doing right now, shared between [ProxyCaptureService] (writer) and
 * [HttpCaptureActivity] (reader).
 *
 * The original proxy value is kept in SharedPreferences
 * ([ProxyCaptureService.PREF_HTTP_PROXY_BACKUP]) as well: if the process is killed while
 * capturing, the setting is still left pointing at a dead local port and the next start has to
 * restore it before taking a new backup - otherwise the dead `127.0.0.1:<port>` value would be
 * stored as the "original" and never repaired.
 */
@Singleton
class HttpCaptureState @Inject constructor(
    @ApplicationContext context: Context,
    private val proxySystemSettings: ProxySystemSettings,
) {

    private val preferences = PreferenceManager.getDefaultSharedPreferences(context)

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** The port the local proxy listens on, `0` while it is not running. */
    private val _port = MutableStateFlow(0)
    val port: StateFlow<Int> = _port.asStateFlow()

    /** True while `settings put global http_proxy` points at the running proxy. */
    private val _proxySet = MutableStateFlow(false)
    val proxySet: StateFlow<Boolean> = _proxySet.asStateFlow()

    /** The last failure as a readable message, `null` when everything went fine. */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** The `http_proxy` value read before the capture started, `null` when nothing to restore. */
    private val _backup = MutableStateFlow(loadBackup())
    val backup: StateFlow<String?> = _backup.asStateFlow()

    fun started(port: Int) {
        _running.value = true
        _port.value = port
        _proxySet.value = true
        _lastError.value = null
    }

    fun stopped() {
        _running.value = false
        _port.value = 0
        _proxySet.value = false
    }

    fun failed(message: String) {
        _running.value = false
        _port.value = 0
        _proxySet.value = false
        _lastError.value = message
    }

    fun clearError() {
        _lastError.value = null
    }

    /** Remembers the value to put back, on disk too (see the class comment). */
    fun saveBackup(value: String): Boolean {
        // commit(), not apply(): the value has to be on disk before `settings put` points the
        // device at our loopback port. With apply() a kill in between left the system proxy
        // pointing at a dead port and no backup to restore it from
        val stored = runCatching {
            preferences.edit()
                .putString(ProxyCaptureService.PREF_HTTP_PROXY_BACKUP, value)
                .commit()
        }.onFailure { Timber.w(it, "failed to store the system proxy backup") }
            .getOrDefault(false)

        // Only publish the backup in memory when it is on disk: a failed commit must never let
        // the caller proceed to `settings put` without a durable restore value.
        if (stored) {
            _backup.value = value
        }

        return stored
    }

    /** The original value was written back - there is nothing left to restore. */
    fun clearBackup(): Boolean {
        val cleared = runCatching {
            preferences.edit()
                .remove(ProxyCaptureService.PREF_HTTP_PROXY_BACKUP)
                .commit()
        }.onFailure { Timber.w(it, "failed to clear the system proxy backup") }
            .getOrDefault(false)

        // Only forget the backup in memory once it is really gone from disk: a failed commit
        // has to keep the repair path alive for the next app start
        if (cleared) {
            _backup.value = null
        }

        return cleared
    }

    /**
     * Puts the system proxy back when the process was killed while a capture was running, so
     * the device was left pointing at `127.0.0.1:<dead port>` - a phone in that state has no
     * network at all.
     *
     * Call once from the application (`LogFoxApp`) while a terminal is available:
     *
     * ```
     * val terminal = getSelectedTerminalUseCase() ?: return
     * if (!terminal.ensureAccess()) return
     * runCatching { httpCaptureState.repairIfNeeded(terminal) }
     * ```
     *
     * @return true when nothing is left to repair (no leftover backup, or the restore worked)
     */
    suspend fun repairIfNeeded(terminal: Terminal): Boolean {
        val leftover = _backup.value ?: return true

        val restored = proxySystemSettings.restore(terminal, leftover)

        if (restored.isSuccessful) {
            withContext(Dispatchers.IO) { clearBackup() }

            return true
        }

        Timber.w(
            "failed to repair the system proxy, original %s: %s",
            leftover,
            restored.errorOutput.trim().ifEmpty { "exit code ${restored.exitCode}" },
        )

        return false
    }

    private fun loadBackup(): String? = runCatching {
        preferences.getString(ProxyCaptureService.PREF_HTTP_PROXY_BACKUP, null)
    }.getOrNull()
}
