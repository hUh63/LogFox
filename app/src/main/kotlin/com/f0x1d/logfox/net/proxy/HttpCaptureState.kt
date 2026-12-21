package com.f0x1d.logfox.net.proxy

import android.content.Context
import androidx.preference.PreferenceManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    fun saveBackup(value: String) {
        runCatching {
            preferences.edit()
                .putString(ProxyCaptureService.PREF_HTTP_PROXY_BACKUP, value)
                .apply()
        }.onFailure { Timber.w(it, "failed to store the system proxy backup") }

        _backup.value = value
    }

    /** The original value was written back - there is nothing left to restore. */
    fun clearBackup() {
        runCatching {
            preferences.edit()
                .remove(ProxyCaptureService.PREF_HTTP_PROXY_BACKUP)
                .apply()
        }.onFailure { Timber.w(it, "failed to clear the system proxy backup") }

        _backup.value = null
    }

    private fun loadBackup(): String? = runCatching {
        preferences.getString(ProxyCaptureService.PREF_HTTP_PROXY_BACKUP, null)
    }.getOrNull()
}
