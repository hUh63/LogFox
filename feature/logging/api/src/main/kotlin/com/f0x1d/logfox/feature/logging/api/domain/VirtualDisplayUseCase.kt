package com.f0x1d.logfox.feature.logging.api.domain

/**
 * Brings up a hidden virtual display and keeps a live log window on it.
 *
 * The display is created by an `app_process` host running as the shell user (the same Shizuku
 * channel the kernel-log terminal uses), because `DisplayManager.createVirtualDisplay` is not
 * available to a normal app.
 */
interface VirtualDisplayUseCase {

    sealed interface Result {
        data class Ready(val displayId: Int) : Result

        /** Shizuku is missing, not running, or LogFox was not granted access to it. */
        data object ShizukuUnavailable : Result

        data class Failed(val message: String) : Result
    }

    /** Whether the privileged channel needed to create a display exists right now. */
    suspend fun isSupported(): Boolean

    /** Display id of a running host, or null when nothing is running. */
    suspend fun runningDisplayId(): Int?

    /** Deploys the host if needed, starts it, and puts the log window on the new display. */
    suspend fun start(): Result

    /** Releases the display. Safe to call when nothing is running. */
    suspend fun stop()
}
