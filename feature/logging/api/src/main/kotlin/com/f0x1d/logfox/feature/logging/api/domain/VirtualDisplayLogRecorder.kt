package com.f0x1d.logfox.feature.logging.api.domain

import kotlinx.coroutines.flow.StateFlow

/** State of the virtual display's own log recording session. */
enum class VirtualDisplayLogRecordingState { IDLE, RECORDING }

/** A finished virtual display log recording. */
data class VirtualDisplayLogRecording(
    val title: String,
    val path: String,
    val lines: Int,
)

/**
 * The virtual display's own log recorder.
 *
 * This used to be the app's global log recording: one session for the whole app, started and
 * stopped from the main screen and the notification. Driving that from the display was wrong:
 * the display could not record while the user was recording, stopping the global recording
 * stopped the display's, and the file contained everything the app was logging instead of what
 * the display was showing.
 *
 * This session is independent: it has its own state, its own file and its own database row
 * (inserted into the same Recordings list so it can be opened, shared and deleted like any other
 * recording). It captures the lines that pass the display's own filter (level mask + query plus
 * the enabled user filters), runs alongside the global recording without touching it, and is
 * closed automatically when the virtual display stops.
 */
interface VirtualDisplayLogRecorder {

    val state: StateFlow<VirtualDisplayLogRecordingState>

    /**
     * Starts recording the lines passing [filter] (plus the enabled user filters).
     *
     * Returns false when the recording session could not be created (storage error); a session
     * that is already running is left untouched and true is returned.
     */
    suspend fun start(filter: VirtualDisplayFilter = VirtualDisplayFilter.NONE): Boolean

    /**
     * Stops the running session, flushes the file and saves it into the Recordings list.
     *
     * Returns null when no session was running.
     */
    suspend fun stop(): VirtualDisplayLogRecording?

    /** Result of the last [stop] that actually saved a recording (null when nothing was saved). */
    val lastStoppedRecording: VirtualDisplayLogRecording? get() = null

    /**
     * Why the last session ended because its file could not be written, or null when it did not.
     *
     * A write failure used to be a `Log.w` nobody read: the session kept saying REC while the
     * file stopped growing, and [stop] then reported "nothing was recorded" - indistinguishable
     * from a session whose filter matched no line. Reset by the next [start].
     */
    val lastWriteError: String? get() = null
}
