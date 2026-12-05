package com.f0x1d.logfox.feature.logging.api.presentation

interface LoggingServiceDelegate {
    fun clearLogs()
    fun restartLogging()

    /**
     * Makes sure the service is alive and a collector is running, without disturbing a healthy
     * session. Called whenever the app returns to the foreground.
     */
    fun ensureLogging()
    fun killService()
}
