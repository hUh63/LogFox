package com.f0x1d.logfox.feature.logging.impl.vdisplay

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.preference.PreferenceManager
import android.util.Base64
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayApp
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayLogRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayRecorder
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.di.ShizukuTerminal
import com.f0x1d.logfox.feature.terminals.api.model.TerminalProcess
import com.f0x1d.logfox.feature.terminals.api.model.TerminalResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Virtual display through the `shell` user, reusing the Shizuku terminal LogFox already ships
 * for the kernel log. See [VirtualDisplayUseCase] for why a privileged channel is required.
 *
 * The host (`vd.jar`, from MerlinShieh/vdisplay-android) is kept in this module's assets and
 * deployed to `/data/local/tmp` on first use. It creates a 720x1280 public display and stays
 * alive until `/data/local/tmp/vdisplay.stop` appears.
 */
@Singleton
internal class VirtualDisplayUseCaseImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @ShizukuTerminal private val shizukuTerminal: Terminal,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
    private val virtualDisplayLogRecorder: VirtualDisplayLogRecorder,
    private val virtualDisplayRecorder: VirtualDisplayRecorder,
) : VirtualDisplayUseCase {

    /** Why the last host start failed, so [start] can say it instead of "it did not start". */
    @Volatile
    private var lastHostFailure: String? = null

    /**
     * Until when host-side capture is skipped, because the last request timed out / returned
     * nothing (e.g. the bundled legacy host, which has no capture protocol).
     *
     * This used to be a permanent `Boolean?` flag: one failed capture disabled the host for the
     * rest of the process, which is how a single slow frame turned into "capture failed forever".
     */
    @Volatile
    private var hostCaptureBlockedUntil = 0L

    /**
     * Last `screencap` fallback frame and when/for which display it was taken, so the next poll
     * within [SCREENCAP_CACHE_MS] does not pay another privileged process + PNG write.
     *
     * One immutable snapshot in a @Volatile reference: the three separate fields could be
     * observed half-updated across threads, and [stopLocked] clearing them without
     * [captureMutex] let an in-flight capture publish its stale frame into the next session.
     */
    @Volatile
    private var lastScreencap: ScreencapCache? = null

    private data class ScreencapCache(
        val at: Long,
        val displayId: Int,
        val bytes: ByteArray,
    )

    // Start/stop are user-driven and each spawns/parks a privileged process; a double tap used
    // to run two hosts and leave the first display unknown to the state file
    private val lifecycleMutex = Mutex()

    /**
     * One capture at a time: the preview dialog and an MCP client can ask at the same moment,
     * and both requests touch the same request/preview files - the second `rm` wiped the file
     * the first was about to read.
     */
    private val captureMutex = Mutex()

    /** Input steps are serialised so a replay and a manual tap never interleave mid-script. */
    private val actionMutex = Mutex()

    /**
     * Serialises every mutation of the host's stream request file (`vdisplay.stream`):
     * previewStream's marker write and its cleanup `rm`, and clearStaleStreamMarker. Without a
     * common lock the old stream's marker check and its `rm` were a TOCTOU window: a new stream
     * could write its marker after the check and before the `rm` ran. Which stream removes the
     * marker is decided by [activeStreams] (whoever brings it to zero), not by a generation
     * number - two overlapping streams can end in either order.
     */
    private val streamMarkerMutex = Mutex()

    /**
     * Readers for [streamCommand]. A single privileged capture needs a thread the timeout can
     * abandon (a blocking pipe read ignores coroutine cancellation), but creating a fresh
     * executor per frame spawned a thread for every polled preview frame. One cached pool reuses
     * idle threads; the timed-out thread is released as soon as its process is destroyed.
     */
    private val captureReaders: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "vdisplay-capture").apply { isDaemon = true }
    }

    /**
     * Display id of a host this process started.
     *
     * [runningDisplayId] is polled from `onResume`, and every poll is a privileged `cat` -
     * a binder round trip per resume just to keep a menu label honest. Until something was
     * started, no host can be running, so the shell is skipped entirely.
     */
    @Volatile
    private var knownDisplayId: Int? = null

    /**
     * When [knownDisplayId] was last confirmed (elapsedRealtime).
     *
     * The cached id was trusted forever: a host killed from outside (low memory, a shell
     * `pkill`, the battery saver) left it in place, and every `input -d <id>` that followed
     * exits 0 while injecting into nothing - so tap/swipe/replay kept reporting success for a
     * display that was gone. After [KNOWN_DISPLAY_TTL_MS] the host process is checked again.
     */
    @Volatile
    private var knownDisplayIdVerifiedAt = 0L

    /**
     * Generation of the current display session: bumped by every start, stop and by the
     * detection of a host that vanished on its own.
     *
     * `perform()` builds its shell scripts from the display id it saw when it started. A stop +
     * start in the middle of a batch made the rest of that batch inject into whatever now owns
     * that display id (a new session of ours, or another app's virtual display) and report
     * success. Every batch now checks that the session it was built for is still the current
     * one.
     */
    private val sessionEpoch = AtomicLong(0L)

    /**
     * When a [stop] was requested, or 0 when none is pending.
     *
     * [start] holds [lifecycleMutex] for the whole deploy + probe + host start (~10-15 s). A stop
     * arriving in that window used to block on the lock for the whole time. Instead it raises
     * this flag, [start] gives up at its next stage boundary (releasing what it created) and the
     * stop gets the lock right after. The timestamp also expires the request: a flag left behind
     * by a stop that never got the lock must not cancel a start that happens minutes later.
     */
    @Volatile
    private var pendingStopRequestAt = 0L

    /**
     * Generation of the stop requests, bumped by every [requestStop].
     *
     * [pendingStopRequestAt] alone was not enough: it expires after [STOP_REQUEST_TTL_MS], so a
     * `start` that took longer than that (a jar deploy plus a host boot easily does) reached its
     * next stage boundary, saw "no stop pending" and launched the display - while the caller that
     * had pressed stop had already been told it was stopping. The generation never expires: a
     * start remembers the value it entered with and unwinds at every stage boundary, no matter
     * how long the stage took. The timestamp keeps its own, narrower job: cancelling a start that
     * enters the lock while a stop is still pending.
     */
    private val stopGeneration = AtomicLong(0L)

    /**
     * Scope for the housekeeping a read path must not wait for - finalizing the log recording of
     * a display that just went away.
     *
     * [ensureRecordingFinished] on the status/preview path cancelled and joined the recording
     * collector, flushed and fsynced its file and inserted a database row: hundreds of
     * milliseconds that ran inside the action lock of a tap and were paid by a read-only
     * `status` as well. It runs here instead, and [stopLocked] waits for it.
     */
    private val maintenanceScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** The last [finishLogRecordingIfActive] job, awaited by [stopLocked]. */
    @Volatile
    private var finishingRecording: Job? = null

    /** Guards the check-and-launch of [finishingRecording] (plain lock: the callers are not suspend). */
    private val recordingFinishLock = Any()

    /**
     * Number of [previewStream] flows of this process currently holding the host's stream request.
     *
     * A stream request file (`vdisplay.stream`) left behind by a process that was killed while
     * streaming makes the host encode and write frames nobody reads, forever. A `start` clears it
     * - but only when this process is not streaming itself, otherwise it would kill the live
     * preview that is starting up right now.
     */
    private val activeStreams = AtomicInteger(0)

    /** Filter + geometry of the last start, so [restart] reproduces the same display. */
    @Volatile
    private var lastFilter: VirtualDisplayFilter = VirtualDisplayFilter.NONE
    @Volatile
    private var lastSize: String? = null

    /** Whether the last start asked for the log window; [restart] reproduces it too. */
    @Volatile
    private var lastShowLogWindow = true

    /** Whether the log window activity currently lives on the display (updated by it). */
    @Volatile
    private var logWindowVisible = false

    /** Cached answer of [detectLogWindow]: display id, elapsedRealtime, what was seen. */
    @Volatile
    private var lastLogWindowProbe: LogWindowProbeCache? = null

    /**
     * One cached [detectLogWindow] answer.
     *
     * A *positive* answer expires after [LOG_WINDOW_VISIBLE_TTL_MS] just like a negative one:
     * only negatives were cached, and a positive one used to be stored in [logWindowVisible],
     * which nothing ever cleared - closing the window from outside (or killing it) then kept
     * reporting "shown" for the rest of the process.
     */
    private data class LogWindowProbeCache(
        val displayId: Int,
        val at: Long,
        val probe: LogWindowProbe,
    )

    /** Display id whose size was already probed without a result (legacy host has no size line). */
    @Volatile
    private var sizeProbedFor: Int? = null

    /**
     * Set after repeated capture failures: an id we still believe in may belong to a host that
     * crashed or was killed, and every surface used to keep reporting that ghost as running.
     */
    @Volatile
    private var hostSuspectDead = false
    @Volatile
    private var captureFailures = 0

    /** When the state file was last seen empty: negative cache for repeated status polls. */
    @Volatile
    private var lastEmptyStateAt = 0L

    /** A successful --probe in this process: the next start of the same jar can skip it. */
    @Volatile
    private var adaptiveProbeOk = false

    /** Geometry from the last state probe (`WxH@DPI`), for status/info callers. */
    @Volatile
    private var knownSize: String? = null

    /** The last host read from the assets: name -> (bytes, sha256), so a restart re-hashes nothing. */
    @Volatile
    private var cachedAsset: Pair<String, Pair<ByteArray, String>>? = null

    override suspend fun isSupported(): Boolean = try {
        shizukuTerminal.isSupported()
    } catch (cancellation: CancellationException) {
        // A cancelled probe must stay cancelled: swallowing it here reported "unsupported"
        // and let the caller go on with a coroutine that was already being torn down
        throw cancellation
    } catch (throwable: Throwable) {
        false
    }

    override suspend fun runningDisplayId(): Int? = withContext(ioDispatcher) {
        val known = knownDisplayId
        val now = SystemClock.elapsedRealtime()

        // Fast path: an id this process started (or verified) recently, while nothing looks
        // broken. Nothing is cached forever: see [KNOWN_DISPLAY_TTL_MS].
        if (known != null && !hostSuspectDead && now - knownDisplayIdVerifiedAt < KNOWN_DISPLAY_TTL_MS) {
            return@withContext known
        }

        // Cached but stale: one `pgrep` re-confirms the host instead of trusting an id that a
        // host killed from outside left behind (input to a dead display id exits 0)
        if (known != null && !hostSuspectDead) {
            return@withContext when (probeHostAlive()) {
                HostProbe.Alive -> {
                    knownDisplayIdVerifiedAt = now
                    known
                }

                HostProbe.Gone -> handleGoneHost(now)

                // Could not check: keep reporting the display instead of inventing a failure
                HostProbe.Unknown -> known
            }
        }

        if (known == null && !hostSuspectDead) {

            // "Nothing running" is cached briefly: the menu refresh and a failing preview both
            // poll this, and each miss used to cost a privileged `cat` of the state file.
            // Guarded with != 0 so a device that just booted (elapsedRealtime < 2 s) does not
            // mistake the initial value for a fresh cached answer.
            if (lastEmptyStateAt != 0L && now - lastEmptyStateAt < EMPTY_STATE_CACHE_MS) {
                return@withContext null
            }

            val first = probeStateAndHost()

            return@withContext when (val probe = first.state) {
                is StateProbe.Running -> confirmRunningProbe(probe, now, first.host)

                StateProbe.None -> {
                    handleStateNone(now)
                    null
                }

                // A failed query says nothing about the display. Treating it as "not running"
                // is what showed "The virtual display is not running" while the host was
                // drawing fine and the log window had just been started on it. Retry once: a
                // single binder blip must not make callers stop their capture loop.
                StateProbe.Unknown -> {
                    val retry = probeStateAndHost()

                    when (val probe = retry.state) {
                        is StateProbe.Running -> confirmRunningProbe(probe, now, retry.host)

                        StateProbe.None -> {
                            handleStateNone(now)
                            null
                        }

                        StateProbe.Unknown -> null
                    }
                }
            }
        }

        // The cached id is suspect: verify the host before reporting it. A query that fails
        // (Unknown) keeps the previous answer and never kills a host.
        val combined = probeStateAndHost()

        val stateId = when (val probe = combined.state) {
            is StateProbe.Running -> {
                knownSize = probe.size
                probe.displayId
            }
            StateProbe.None -> null
            StateProbe.Unknown -> return@withContext known
        }

        if (stateId == null) {
            handleStateNone(SystemClock.elapsedRealtime())
            return@withContext null
        }

        return@withContext when (combined.host) {
            HostProbe.Alive -> {
                knownDisplayId = stateId
                knownDisplayIdVerifiedAt = SystemClock.elapsedRealtime()
                hostSuspectDead = false
                stateId
            }

            HostProbe.Gone -> handleGoneHost(SystemClock.elapsedRealtime())

            // Could not check: keep reporting the display instead of inventing a failure
            HostProbe.Unknown -> stateId
        }
    }

    /**
     * Promotes a state-file reading only after confirming the host process still exists.
     *
     * A residual `vdisplay.state` outlives a killed host. Trusting it refreshed
     * [knownDisplayIdVerifiedAt] for [KNOWN_DISPLAY_TTL_MS] (15 s), so status reported the
     * display as running and `input -d <id>` (which exits 0 for a nonexistent display) kept
     * reporting success on a dead id.
     */
    private suspend fun confirmRunningProbe(
        probe: StateProbe.Running,
        now: Long,
        host: HostProbe,
    ): Int? {
        return when (host) {
            HostProbe.Alive -> {
                knownDisplayId = probe.displayId
                knownDisplayIdVerifiedAt = now
                knownSize = probe.size
                probe.displayId
            }

            HostProbe.Gone -> {
                val id = handleGoneHost(now)
                finishLogRecordingIfActive()
                id
            }

            // Could not check: report the id without promoting it into the verified cache,
            // so the next call probes the host again instead of trusting a stale file.
            HostProbe.Unknown -> probe.displayId
        }
    }

    /**
     * Tears down a host that is provably gone, or hands the teardown over to whoever holds
     * [lifecycleMutex]. Returns null: a display that is not running has no id.
     */
    private suspend fun handleGoneHost(now: Long): Int? {
        // Only tear the host down under the lifecycle lock: a concurrent start() may be
        // launching a new host right now, and the old unlocked pkill/rm killed it and left
        // start() reporting Ready for a display that no longer existed
        val tornDown = lifecycleMutex.tryLock()

        if (tornDown) {
            try {
                runCatchingCancellable { stopHost() }
                // stopHost() already removes the state file in its normal path; do it
                // explicitly as well so a stale state file never survives a confirmed Gone
                runCatchingCancellable {
                    shizukuTerminal.executeNow("sh", "-c", "rm -f $STATE_PATH")
                }
            } finally {
                lifecycleMutex.unlock()
            }

            knownDisplayId = null
            knownDisplayIdVerifiedAt = 0L
            knownSize = null
            sizeProbedFor = null
            hostSuspectDead = false
            lastEmptyStateAt = now
            // The host (and with it every window on its display) is gone: the activity's
            // last-reported visibility and the cached probe described a display that no
            // longer exists - a stale `true` made MCP status report the log window as shown
            logWindowVisible = false
            lastLogWindowProbe = null
            sessionEpoch.incrementAndGet()
            finishLogRecordingIfActive()
        } else {
            // Someone (start/stop) holds the lock: leave its display id alone and keep
            // the state file for the next locked call to clean up. This branch used to
            // clear knownDisplayId and immediately reset hostSuspectDead to false,
            // which both defeated the "suspect dead" hand-off and made a concurrent
            // start()'s display look gone - stopping the preview stream and closing
            // the active log recording for a display that was just coming up.
            hostSuspectDead = true
        }

        return null
    }

    /**
     * The state file says "no display": clear the verified id/size caches and invalidate the
     * in-flight session so scripts, taps and recordings cannot keep targeting a dead display.
     */
    private fun handleStateNone(now: Long) {
        lastEmptyStateAt = now
        knownDisplayId = null
        knownDisplayIdVerifiedAt = 0L
        knownSize = null
        sizeProbedFor = null
        hostSuspectDead = false
        logWindowVisible = false
        lastLogWindowProbe = null
        sessionEpoch.incrementAndGet()
        finishLogRecordingIfActive()
    }

    /**
     * Finalizes the display's own log recording when the display disappeared on its own.
     *
     * Fire and forget: this runs on the status/preview read path (see [runningDisplayId]) where
     * the cancelAndJoin + flush + fsync + database insert of the recording used to block for
     * hundreds of milliseconds - inside the action lock when the caller was a tap. [stopLocked]
     * awaits the job, so a stop still ends with the recording saved.
     */
    private fun finishLogRecordingIfActive() {
        // Check-and-launch in one synchronized block: the volatile flag alone left a window in
        // which two callers (a status probe on a vanished host and stopLocked awaiting the job)
        // both saw no active job and started two concurrent stops of the same recording - and
        // overwriting the handle made [awaitRecordingFinished] join only the newest launch
        synchronized(recordingFinishLock) {
            if (finishingRecording?.isActive == true) return

            finishingRecording = maintenanceScope.launch {
                runCatching { virtualDisplayLogRecorder.stop() }
                    .onFailure { Timber.w(it, "Failed to finish virtual display log recording") }
            }
        }
    }

    /** Waits (bounded) for an asynchronous [finishLogRecordingIfActive] to finish. */
    private suspend fun awaitRecordingFinished() {
        val job = synchronized(recordingFinishLock) { finishingRecording } ?: return

        if (withTimeoutOrNull(RECORDING_FINALIZE_WAIT_MS) { job.join() } == null) {
            Timber.w("Timed out waiting for the virtual display log recording to finish")
        }

        synchronized(recordingFinishLock) { if (finishingRecording === job) finishingRecording = null }
    }

    override suspend fun runningDisplaySize(): String? = withContext(ioDispatcher) {
        // The cached size is only valid while the same display is still the running one
        val id = knownDisplayId ?: return@withContext null

        knownSize?.let { return@withContext it }

        // A host that never reports a size (the bundled legacy one) would otherwise be probed
        // on every preview capture - one privileged `cat` per second
        if (sizeProbedFor == id) return@withContext LEGACY_GEOMETRY

        val probe = probeState()
        val size = (probe as? StateProbe.Running)?.size

        // Mark as probed only when the host answered: an Unknown (binder blip / host still
        // starting) used to be remembered forever, leaving the size unknown and every tap offset
        if (probe is StateProbe.Running) {
            sizeProbedFor = id

            // A running host that reports no size is the bundled legacy one, whose geometry is
            // fixed: without this fallback callers got null and dropped every tap
            val resolved = size ?: LEGACY_GEOMETRY
            knownSize = resolved

            return@withContext resolved
        }

        null
    }

    /** Probes state and host once more when the first query failed (a single binder blip). */
    private suspend fun probeStateAndHostWithRetry(): CombinedProbe {
        val first = probeStateAndHost()

        return if (first.state is StateProbe.Unknown) probeStateAndHost() else first
    }

    /**
     * Status snapshot from a single state probe.
     *
     * `status` used to call [runningDisplayId], [runningDisplaySize] and [logWindowOnDisplay]
     * one after another: up to five privileged shell calls (a probe that retried, a size probe, a
     * `dumpsys` for the window) for one line of text. This answers from the state file plus - only
     * when the cached answer is stale - one `dumpsys` for the window.
     */
    override suspend fun state(): VirtualDisplayUseCase.State = withContext(ioDispatcher) {
        val probe = probeStateAndHostWithRetry()

        val now = SystemClock.elapsedRealtime()

        if (probe.state !is StateProbe.Running) {
            if (probe.state == StateProbe.None) {
                handleStateNone(now)
            }

            return@withContext VirtualDisplayUseCase.State(
                logWindowKnown = probe.state == StateProbe.None,
                hostFailure = lastHostFailure,
            )
        }

        val displayId = probe.state.displayId
        // A residual state file alone is not proof of a running host: the combined probe checks
        // the host pid before refreshing knownDisplayIdVerifiedAt (taps rely on it for 15 s).
        when (probe.host) {
            HostProbe.Gone -> {
                handleGoneHost(now)
                finishLogRecordingIfActive()
                return@withContext VirtualDisplayUseCase.State(
                    logWindowKnown = true,
                    hostFailure = lastHostFailure,
                )
            }

            HostProbe.Alive -> {
                knownDisplayId = displayId
                knownDisplayIdVerifiedAt = now
                if (probe.state.size != null) knownSize = probe.state.size
            }

            HostProbe.Unknown -> Unit
        }

        // Always the (short-TTL cached) probe: the `if (logWindowVisible)` shortcut skipped it
        // entirely, so a flag left true by a window that never stayed on the display (or by a
        // host that died afterwards) reported the window as shown forever. The flag is only the
        // fallback when the probe cannot tell.
        val window = detectLogWindow(displayId)

        VirtualDisplayUseCase.State(
            displayId = displayId,
            // A running host with no `size=` line is the bundled legacy host (fixed 720x1280):
            // reporting null left the preview without geometry, so every tap was dropped
            geometry = probe.state.size ?: knownSize ?: LEGACY_GEOMETRY,
            logWindowVisible = window == LogWindowProbe.VISIBLE ||
                (window == LogWindowProbe.UNKNOWN && logWindowVisible),
            logWindowKnown = window != LogWindowProbe.UNKNOWN,
        )
    }

    /**
     * Display id of an adaptive host that came up just after [startWith] gave up waiting.
     *
     * Each probe is bounded by [ADAPTIVE_RECOVERY_PROBE_MS] and there are only
     * [ADAPTIVE_RECOVERY_CHECKS] of them, so the recovery stays small next to the 5 s deadline
     * of one privileged call. A probe that answers "no state" is not fatal either: the caller
     * still falls back to the bundled host, it just does not disable the adaptive one.
     */
    private suspend fun awaitAdaptiveDisplayId(generation: Long): Int? {
        repeat(ADAPTIVE_RECOVERY_CHECKS) {
            // A stop that is waiting for the lifecycle lock ends the recovery instead of
            // spending another probe on a display that is about to be released
            if (stopRequestedSince(generation)) return null

            // The host is still starting: give it a moment before asking again
            delay(ADAPTIVE_RECOVERY_INTERVAL_MS)

            val probe = withTimeoutOrNull(ADAPTIVE_RECOVERY_PROBE_MS) { probeState() }

            if (probe is StateProbe.Running) return probe.displayId
        }

        return null
    }

    override suspend fun start(
        filter: VirtualDisplayFilter,
        size: String?,
        showLogWindow: Boolean,
    ): VirtualDisplayUseCase.Result {
        // `size` is interpolated into the privileged `sh -c` host script: only `WxH[@DPI]`
        // may get through, anything else is dropped (the host auto-detects instead)
        val safeSize = sanitizeSize(size)

        return lifecycleMutex.withLock {
            // The stop generation this start belongs to. Every stage boundary below compares it:
            // a stop requested while a stage runs (a jar deploy, a host boot) bumps the
            // generation and this start unwinds instead of launching a display that the caller
            // was already told is stopping. `pendingStopRequestAt` alone could not do this - it
            // expires after STOP_REQUEST_TTL_MS, and a start that takes longer than that used to
            // carry on and report Ready.
            val entryGeneration = stopGeneration.get()

            // Whether this start actually called startHost and spawned a new host process.
            // Only that evidence (never a global pgrep) authorises cancelling this start to
            // tear down a host that might belong to another caller.
            var spawnedNewHost = false
            var adoptedExistingHost = false

            try {
                // A recording still being finalized by the maintenance scope has to be closed before
                // a new session claims the recorder
                withContext(ioDispatcher) { awaitRecordingFinished() }

            val result = withContext(ioDispatcher) {
                // A stop() arrived while this start was waiting for the lock: nothing may be left
                // behind, so make sure the display is really gone before bailing out
                if (stopRequested()) {
                    clearStopRequest()
                    stopLocked()

                    return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                }

                if (!isSupported()) {
                    // Starting a display is an explicit action (menu, preview dialog, MCP):
                    // ask for the Shizuku grant interactively once instead of failing
                    // without ever showing the permission prompt. Cancellation is rethrown:
                    // runCatching turned a cancelled start into "Shizuku unavailable"
                    val granted = try {
                        shizukuTerminal.ensureAccess()
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        false
                    }

                    if (!granted) return@withContext VirtualDisplayUseCase.Result.ShizukuUnavailable
                }

                // A transient binder failure must not start a second host on top of a
                // running one: retry the probe once before giving up
                val existingProbe = probeStateAndHostWithRetry()

                if (existingProbe.state is StateProbe.Unknown) {
                    return@withContext VirtualDisplayUseCase.Result.Failed(
                        "Could not read the virtual display state (Shizuku did not answer)",
                    )
                }

                val existing = (existingProbe.state as? StateProbe.Running)?.displayId

                if (existingProbe.state is StateProbe.Running) {
                    knownSize = existingProbe.state.size
                }

                if (existing != null) {
                    knownDisplayId = existing
                    knownDisplayIdVerifiedAt = SystemClock.elapsedRealtime()

                    // Unknown counts as alive here: starting a second host on top of a live
                    // one would leave two displays and one state file
                    if (existingProbe.host != HostProbe.Gone) {
                        if (stopRequestedSince(entryGeneration)) {
                            return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                        }

                        // Claim the existing host BEFORE clearing the stream marker: if this
                        // coroutine is cancelled right after the marker is removed, the catch
                        // below must know we adopted a running display instead of killing it.
                        adoptedExistingHost = true
                        clearStaleStreamMarker()

                        return@withContext launchOn(
                            existing,
                            filter,
                            showLogWindow,
                            size = safeSize,
                            generation = entryGeneration,
                        )
                    }

                    // The state file outlives a host that crashed or was killed
                    Timber.w("Stale virtual display state for display $existing, restarting the host")
                    stopHost()
                    knownDisplayId = null
                    knownDisplayIdVerifiedAt = 0L
                }

                // From here on no healthy host existed: this start owns whatever it spawns,
                // including a host that appeared right before its cancellation. The flag itself
                // is only set by startWith's onSpawn callback, right before startHost runs.
                if (stopRequestedSince(entryGeneration)) {
                    return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                }

                // The adaptive jar is built with d8 --min-api 26 (dex 038): API 24/25 cannot load
                // it, so probing it there only costs a deploy + app_process start every time
                if (!isAdaptiveDisabled() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    // Preferred build: display size/density read from the real main display
                    val reportedId = startWith(
                        ASSET_ADAPTIVE,
                        ADAPTIVE_JAR_PATH,
                        probe = true,
                        size = safeSize,
                        generation = entryGeneration,
                        onSpawn = { spawnedNewHost = true },
                    )

                    // A stop that arrived during the deploy/host start wins: the teardown at the
                    // end of this method (and stop() itself) releases whatever came up
                    if (stopRequestedSince(entryGeneration)) {
                        return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                    }

                    // One missed state file is not proof that the jar is incompatible: the
                    // host start already waits ~3.6 s, and a slow device can bring the display
                    // up right after that. Probing twice more stays well inside the 5 s budget
                    // of a single privileged call and keeps a slow start from disabling the
                    // adaptive host for [ADAPTIVE_RETRY_MS].
                    val adaptiveId = reportedId ?: awaitAdaptiveDisplayId(entryGeneration)

                    // The recovery probes take seconds as well: check again before treating the
                    // missing display id as a broken jar
                    if (stopRequestedSince(entryGeneration)) {
                        return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                    }

                    if (adaptiveId != null) {
                        knownDisplayId = adaptiveId
                        knownDisplayIdVerifiedAt = SystemClock.elapsedRealtime()
                        knownSize = null
                        sizeProbedFor = null
                        hostCaptureBlockedUntil = 0L
                        captureFailures = 0
                        hostSuspectDead = false
                        lastEmptyStateAt = 0L

                        return@withContext launchOn(
                            adaptiveId,
                            filter,
                            showLogWindow,
                            size = safeSize,
                            generation = entryGeneration,
                        )
                    }

                    // That build could not start here (old ART, hidden-API enforcement, ...).
                    // Remember it for a while so the next start does not pay another timeout,
                    // and fall back to the known-good 720x1280 host. A deploy failure is a
                    // Shizuku transport hiccup, not proof that the jar is incompatible.
                    val failure = lastHostFailure

                    if (failure == null || !failure.startsWith("deploy failed")) {
                        disableAdaptive(failure ?: "no display id")
                    }

                    stopHost()
                }

                // Same as above: a stop that arrived during the adaptive attempt ends the start
                // before the bundled host is deployed
                if (stopRequestedSince(entryGeneration)) {
                    return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                }

                // No probe for the bundled host: it predates `--probe`, and running it with
                // an unknown argument would create a display and then idle for five minutes.
                // The bundled host has a fixed geometry: a requested size cannot be honoured
                val legacyId = startWith(
                    ASSET_LEGACY,
                    LEGACY_JAR_PATH,
                    probe = false,
                    size = null,
                    generation = entryGeneration,
                    onSpawn = { spawnedNewHost = true },
                )

                if (legacyId == null) {
                    // A stop that arrived during the start is not a host failure: it must say so
                    // instead of blaming the host for a display nobody is going to look at
                    if (stopRequestedSince(entryGeneration)) {
                        return@withContext VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                    }

                    return@withContext VirtualDisplayUseCase.Result.Failed(
                        lastHostFailure ?: "the host did not report a display id",
                    )
                }

                knownDisplayId = legacyId
                knownDisplayIdVerifiedAt = SystemClock.elapsedRealtime()
                // The bundled host has a fixed 720x1280@320 geometry and writes no `size=` line
                knownSize = LEGACY_GEOMETRY
                sizeProbedFor = null
                hostCaptureBlockedUntil = 0L
                captureFailures = 0
                hostSuspectDead = false
                lastEmptyStateAt = 0L

                launchOn(legacyId, filter, showLogWindow, size = null, generation = entryGeneration)
            }

            if (stopRequestedSince(entryGeneration)) {
                // A stop() arrived while this start was holding the lifecycle lock (it could not
                // wait for it): hand the lock over with everything this start created already
                // released, instead of leaving a display running that nobody asked for
                // NonCancellable, exactly like stop(): a cancellation here aborted the
                // teardown inside stopLocked() (its first suspension point) and left the host
                // and its display running while the caller had been told it stopped
                withContext(NonCancellable + ioDispatcher) {
                    clearStopRequest()
                    stopLocked()
                }

                if (result is VirtualDisplayUseCase.Result.Ready) {
                    VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
                } else {
                    result
                }
            } else {
                result
            }
            } catch (cancellation: CancellationException) {
                // A cancelled start (preview closed, MCP request aborted) used to leave the host
                // it had already spawned detached: no stopHost(), a residual vdisplay.state and a
                // stale stream marker, plus a verified display id that pointed at nothing. Clean
                // up under NonCancellable while still holding lifecycleMutex, but only when this
                // start actually spawned a new host - never when it merely adopted an
                // already-running display (a global pgrep here killed another caller's host).
                withContext(NonCancellable + ioDispatcher) {
                    if (spawnedNewHost && !adoptedExistingHost) {
                        cleanupCancelledStart()
                    }
                }

                throw cancellation
            }
        }
    }

    /** NonCancellable teardown of a host whose [start] was cancelled. Caller holds lifecycleMutex. */
    private suspend fun cleanupCancelledStart() {
        runCatchingCancellable { stopHost() }
        runCatchingCancellable { clearStaleStreamMarker() }

        knownDisplayId = null
        knownDisplayIdVerifiedAt = 0L
        // lastHostFailure is kept on purpose: a start that was cancelled (e.g. an MCP call that
        // timed out) should still explain why the host was not there
        sizeProbedFor = null
        knownSize = null
        logWindowVisible = false
        lastLogWindowProbe = null
        logWindowNonce = ""
        clearLogWindowNonces()
        hostSuspectDead = false
        hostCaptureBlockedUntil = 0L
        captureFailures = 0
        lastEmptyStateAt = SystemClock.elapsedRealtime()
        captureMutex.withLock { lastScreencap = null }
        // Invalidate scripts built against the display this start may have brought up
        sessionEpoch.incrementAndGet()
        finishLogRecordingIfActive()
    }

    override suspend fun restart(): VirtualDisplayUseCase.Result {
        stop()

        return start(lastFilter, lastSize, lastShowLogWindow)
    }

    /**
     * Puts the log window (or bare display) on [displayId] and remembers what [start] asked for.
     *
     * The write-back lives here rather than at the end of [start]: every path of start() returns
     * through this function, and two of them returned early, so a start that reused a running
     * host or the adaptive host never updated [lastFilter]/[lastSize]/[lastShowLogWindow] -
     * restart() then reproduced the parameters of an older display. Only a start that really
     * produced a display ([VirtualDisplayUseCase.Result.Ready]) replaces them: a failed start
     * used to poison restart() with a filter/size that never took effect.
     */
    private suspend fun launchOn(
        displayId: Int,
        filter: VirtualDisplayFilter,
        showLogWindow: Boolean = true,
        size: String? = null,
        generation: Long = stopGeneration.get(),
    ): VirtualDisplayUseCase.Result {
        // The start that got here was told to stop while its last stage was running: do not put
        // a window on a display that is being released
        if (stopRequestedSince(generation)) {
            return VirtualDisplayUseCase.Result.Failed(START_CANCELLED_MESSAGE)
        }

        val result = if (!showLogWindow) {
            // Bare display mode: the display exists on its own, no log window on top of it.
            // The in-memory flag is false after a process restart even though the window is
            // still on the display, so probe it like updateFilter() does. An unknown probe is
            // closed as well: sending the finish broadcast costs nothing when no window is there
            if (logWindowVisible || detectLogWindow(displayId) != LogWindowProbe.ABSENT) {
                closeLogWindowLocked()
            }

            VirtualDisplayUseCase.Result.Ready(displayId)
        } else if (!showOnDisplay(displayId, filter)) {
            val reason = "Display $displayId was created but the log window could not be started on it."
            lastHostFailure = reason
            VirtualDisplayUseCase.Result.Failed(reason)
        } else {
            VirtualDisplayUseCase.Result.Ready(displayId)
        }

        if (result is VirtualDisplayUseCase.Result.Ready) {
            lastFilter = filter
            lastSize = size
            lastShowLogWindow = showLogWindow
            // A display that just came up is a session of its own: a script that was still
            // running against the previous display id must not inject into it
            sessionEpoch.incrementAndGet()
            // A display that answers is a healthy host: the flags a previous, dead host left
            // behind (suspect-dead, a capture back-off, the failure counter) used to survive the
            // reuse path completely, so the first capture of a fresh display was skipped again
            resetHostHealth()
        }

        return result
    }

    /**
     * Forgets everything a previous host made us believe about its health.
     *
     * Called once a start really has a display on screen, no matter which path produced it
     * (fresh host, reused host, adaptive or legacy jar).
     */
    private fun resetHostHealth() {
        hostSuspectDead = false
        hostCaptureBlockedUntil = 0L
        captureFailures = 0
        lastEmptyStateAt = 0L
    }

    override suspend fun launchLogWindowOnDisplay(filter: VirtualDisplayFilter): Int? =
        withContext(ioDispatcher) {
            lifecycleMutex.withLock {
                val displayId = activeDisplayId() ?: return@withContext null

                // No explicit filter: bring the window back the way the display was started,
                // instead of dropping the mirrored levels/query
                val effective = if (filter == VirtualDisplayFilter.NONE) lastFilter else filter

                // Only remember what actually reached the display: a failed launch used to be
                // stored as "the filter of this display", so every later restart/launchLogWindow
                // with an empty filter replayed a filter that was never applied
                val applied = showOnDisplay(displayId, effective)

                if (applied) lastFilter = effective

                if (applied) displayId else null
            }
        }

    override suspend fun launchLogWindow(filter: VirtualDisplayFilter): Boolean =
        launchLogWindowOnDisplay(filter) != null

    override suspend fun closeLogWindowOnDisplay(): Int? = withContext(ioDispatcher) {
        // Without the lifecycle lock a close racing with stop() could leave the flag set on a
        // display that no longer exists
        lifecycleMutex.withLock {
            val displayId = activeDisplayId() ?: return@withContext null

            if (closeLogWindowLocked()) displayId else null
        }
    }

    override suspend fun closeLogWindow(): Boolean = closeLogWindowOnDisplay() != null

    /**
     * Body of [closeLogWindow] for callers that already hold [lifecycleMutex].
     *
     * `start()` -> `launchOn(showLogWindow = false)` used to call the public function while
     * holding the (non-reentrant) lifecycle mutex, deadlocking the whole virtual display module.
     */
    private suspend fun closeLogWindowLocked(): Boolean {
        if (activeDisplayId() == null) return false

        val sent = runCatching {
            context.sendBroadcast(
                Intent(VirtualDisplayUseCase.ACTION_FINISH_LOGS).setPackage(context.packageName),
            )
        }.isSuccess

        if (sent) {
            logWindowVisible = false
            lastLogWindowProbe = null
            // Aligned with stopLocked(): a window that is gone must not be launchable with the
            // nonce of an intent that was captured before it was closed
            logWindowNonce = ""
            clearLogWindowNonces()
        }

        return sent
    }

    override fun setLogWindowVisible(visible: Boolean) {
        logWindowVisible = visible
        lastLogWindowProbe = null
    }

    override fun isLogWindowVisible(): Boolean = logWindowVisible

    /**
     * Whether the log window is really on the running display.
     *
     * The process-local flag is only what the window activity reported here: it is false after a
     * process restart even though the window is still on the display, and true for a window that
     * was killed from outside. When it says nothing, the display's task list is read (with the
     * short cache of [detectLogWindow]).
     */
    override suspend fun logWindowOnDisplay(): Boolean = withContext(ioDispatcher) {
        val displayId = activeDisplayId() ?: return@withContext false

        // Probe first (short TTL cache): the flag is what the window activity last reported to
        // THIS process, which stayed true after a window that never stayed on the display and
        // after the host died - the shortcut that trusted it answered "shown" forever
        when (detectLogWindow(displayId)) {
            LogWindowProbe.VISIBLE -> true
            LogWindowProbe.ABSENT -> false
            // The query failed: fall back to what the window activity told this process instead
            // of answering "hidden" for a window that is on the display
            LogWindowProbe.UNKNOWN -> logWindowVisible
        }
    }


    /** Deploys [asset] to [jarPath], optionally probes it and starts it; null on failure. */
    private suspend fun startWith(
        asset: String,
        jarPath: String,
        probe: Boolean,
        size: String?,
        generation: Long,
        onSpawn: () -> Unit = {},
    ): Int? {
        lastHostFailure = null

        // A stop waiting for the lifecycle lock: do not deploy or spawn anything for a display
        // that is on its way out. No lastHostFailure either - this is not a host failure, and
        // start() disables the adaptive jar for failures.
        if (stopRequestedSince(generation)) return null

        deployHost(asset, jarPath)?.let { failure ->
            Timber.w("Deploying $asset failed: $failure")
            lastHostFailure = "deploy failed: $failure"

            return null
        }

        if (stopRequestedSince(generation)) return null

        // A jar that cannot even load its main class (Java bytecode instead of dex, a jar the
        // runtime rejects, hidden-API blocked createVirtualDisplay) fails in under a second and
        // used to be indistinguishable from "the display took 15 s to appear". Probe first: it
        // turns a 15 s wait plus a tombstone into one quick, explainable failure.
        // The probe spawns app_process for ~1 s; a previous successful probe in this process
        // means the same jar + same runtime still passes, so a restart skips it
        if (probe && !adaptiveProbeOk) {
            if (!probeHost(jarPath)) {
                currentCoroutineContext().ensureActive()

                lastHostFailure = "probe failed: ${hostLogTail() ?: "no host log"}"

                return null
            }

            adaptiveProbeOk = true
        }

        if (stopRequestedSince(generation)) return null

        // Record that this start is about to spawn a host before the privileged call, so a
        // cancellation during startHost's state wait still cleans up the process it launched.
        onSpawn()
        val displayId = startHost(jarPath, size)

        // A cancelled start must not fall through to disableAdaptive() / stopHost()
        currentCoroutineContext().ensureActive()

        if (displayId == null && !stopRequestedSince(generation)) {
            lastHostFailure = "the host did not report a display id: ${hostLogTail() ?: "no host log"}"
        }

        return displayId
    }

    /** Runs the host with `--probe`: validates context + hidden-API access, creates nothing. */
    private suspend fun probeHost(jarPath: String): Boolean {
        return try {
            val result = shizukuTerminal.executeNow(
                "sh",
                "-c",
                "CLASSPATH=$jarPath app_process -Djava.class.path=$jarPath /system/bin vd.VdMain --probe " +
                    "2>&1 | tail -n 20",
            )

            val output = result.output

            Timber.d("Host probe for $jarPath: $output")

            output.contains("PROBE_OK")
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            // A cancelled start (preview page closed, MCP request aborted) used to be cached
            // as a failed probe, which disabled the adaptive host for 10 minutes
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Probing $jarPath failed")

            false
        }
    }

    override suspend fun currentFilter(): VirtualDisplayFilter = lastFilter

    override suspend fun updateFilter(
        filter: VirtualDisplayFilter,
    ): VirtualDisplayUseCase.FilterUpdate = withContext(ioDispatcher) {
        // Serialized with start/stop: a filter update racing a stop could relaunch the window
        // on a display that was just released (or touch a stale display id)
        lifecycleMutex.withLock {
            val displayId = activeDisplayId()
                ?: return@withLock VirtualDisplayUseCase.FilterUpdate.NO_DISPLAY

            // A bare display has no window to update: re-launching the activity here would make
            // the hidden window pop back up just because the main list's filter changed. After an
            // app process restart the in-memory flag is false even though the window is still on
            // the display (the activity that sets it never ran in this process), so the task
            // list is probed (short TTL cache); the flag is only the fallback for a failed probe
            val probe = when (val detected = detectLogWindow(displayId)) {
                LogWindowProbe.UNKNOWN -> if (logWindowVisible) LogWindowProbe.VISIBLE else LogWindowProbe.UNKNOWN
                else -> detected
            }

            when (probe) {
                // The probe failed (or its output could not be read). This used to be taken for
                // "the window is not there": the filter was stored and the caller was told the
                // window was hidden, both of which were guesses. Change nothing and say so.
                LogWindowProbe.UNKNOWN -> return@withLock VirtualDisplayUseCase.FilterUpdate.UNKNOWN

                LogWindowProbe.ABSENT -> {
                    // Remember it anyway: MCP reports it as stored for the next log_window show=true
                    lastFilter = filter
                    return@withLock VirtualDisplayUseCase.FilterUpdate.STORED_NO_WINDOW
                }

                LogWindowProbe.VISIBLE -> Unit
            }

            if (showOnDisplay(displayId, filter)) {
                lastFilter = filter
                VirtualDisplayUseCase.FilterUpdate.APPLIED
            } else {
                // The `am start` was refused: the filter did not reach the window
                VirtualDisplayUseCase.FilterUpdate.UNKNOWN
            }
        }
    }

    /**
     * Whether the log window activity is on [displayId]; cached briefly to avoid a shell call per filter.
     *
     * Three-state on purpose. The answer used to be a boolean, so a failed privileged query (a
     * `dumpsys` that timed out, a binder blip, a dump that could not be parsed) was reported as
     * "no window on this display" - and the caller then either stored a filter for a window that
     * was there or reported the window as hidden.
     *
     * A positive answer is cached like a negative one, both with a TTL: the old code wrote a
     * positive answer into [logWindowVisible], which nothing ever cleared, so a window that was
     * closed or killed from outside stayed "visible" for the rest of the process.
     */
    private suspend fun detectLogWindow(displayId: Int, force: Boolean = false): LogWindowProbe {
        val now = SystemClock.elapsedRealtime()

        if (!force) {
            lastLogWindowProbe?.let { cached ->
                if (cached.displayId == displayId) {
                    val ttl = if (cached.probe == LogWindowProbe.VISIBLE) {
                        LOG_WINDOW_VISIBLE_TTL_MS
                    } else {
                        LOG_WINDOW_PROBE_CACHE_MS
                    }

                    if (now - cached.at < ttl) return cached.probe
                }
            }
        }

        val dump = try {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "dumpsys activity activities 2>/dev/null | " +
                    "grep -E '^[[:space:]]*Display #|VirtualDisplayLogsActivity'",
            ).output
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Probing the log window on display $displayId failed")
            lastLogWindowProbe = null

            return LogWindowProbe.UNKNOWN
        }

        val probe = when (parseLogWindowPresence(dump, displayId)) {
            DisplayDumpPresence.FOUND -> LogWindowProbe.VISIBLE
            DisplayDumpPresence.NOT_FOUND -> LogWindowProbe.ABSENT
            // The dump carried no `Display #N` header at all: the query came back empty or
            // truncated, which says nothing about the window
            DisplayDumpPresence.UNUSABLE -> LogWindowProbe.UNKNOWN
        }

        lastLogWindowProbe = if (probe == LogWindowProbe.UNKNOWN) {
            null
        } else {
            LogWindowProbeCache(displayId, now, probe)
        }

        return probe
    }

    /** Short-lived cache: package queries + label loading are not free and both the picker and MCP ask often. */
    @Volatile
    private var launchableAppsCache: Pair<Long, List<VirtualDisplayApp>>? = null

    override suspend fun launchableApps(): List<VirtualDisplayApp> = withContext(ioDispatcher) {
        val now = SystemClock.elapsedRealtime()

        launchableAppsCache?.let { (at, cached) ->
            if (now - at < APPS_CACHE_MS) return@withContext cached
        }

        val apps = runCatching {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
                .mapNotNull { info ->
                    val activity = info.activityInfo ?: return@mapNotNull null
                    val label = runCatching { info.loadLabel(pm).toString() }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: activity.packageName

                    VirtualDisplayApp(
                        packageName = activity.packageName,
                        label = label,
                        component = "${activity.packageName}/${activity.name}",
                    )
                }
                .distinctBy { it.component }
                .sortedBy { it.label.lowercase() }
        }.onFailure { Timber.w(it, "Listing launchable apps failed") }
            .getOrDefault(emptyList())

        if (apps.isNotEmpty()) launchableAppsCache = now to apps

        apps
    }

    override suspend fun capturePreview(): ByteArray? = withContext(ioDispatcher) {
        // The session the capture started in: a stop()+start() between resolving the display id
        // and the actual `screencap -d <id>` could otherwise capture whatever display reuses
        // that id now and hand the frame to this (old) session's preview / MCP caller
        val epoch = sessionEpoch.get()

        // Resolved before the capture lock is taken: detecting that a host vanished finishes the
        // display's log recording, which inserts a database row - that had no business holding
        // the lock every other capture waits on
        val displayId = runningDisplayId() ?: return@withContext null

        captureMutex.withLock {
        if (sessionEpoch.get() != epoch) return@withLock null

        val now = SystemClock.elapsedRealtime()

        val hostAttempted = now >= hostCaptureBlockedUntil

        val fromHost = if (hostAttempted) {
            val bytes = requestHostCapture()

            if (bytes != null) {
                hostCaptureBlockedUntil = 0L
                bytes
            } else {
                // A cancelled capture (preview closed, MCP timeout) says nothing about the host
                if (currentCoroutineContext().isActive) {
                    hostCaptureBlockedUntil = now + HOST_CAPTURE_RETRY_MS
                }
                null
            }
        } else {
            null
        }

        val frame = fromHost?.takeIf(::isImageBytes)
            ?: captureWithScreencap(displayId)?.takeIf(::isImageBytes)

        if (frame == null) {
            // Only a failed capture counts when a host capture was really attempted. During
            // the cooldown the host is skipped by design (e.g. the legacy host without a
            // capture protocol) and counting those skips marked a healthy host as dead after
            // one miss - then the "suspect" check could stop a perfectly running display.
            // A cancelled capture (preview page left, MCP timeout) says nothing about the host.
            if (hostAttempted && currentCoroutineContext().isActive) captureFailures++

            if (captureFailures >= MAX_CAPTURE_FAILURES) hostSuspectDead = true
        } else {
            captureFailures = 0
            hostSuspectDead = false
        }

        // The frame belongs to a session that no longer exists: do not hand it out
        if (sessionEpoch.get() != epoch) return@withLock null

        frame
        }
    }

    override fun previewStream(width: Int): Flow<ByteArray> = channelFlow {
        if (runningDisplayId() == null) return@channelFlow

        // 0 (the API default) means "host default": it used to be coerced to the 120 px
        // minimum and every default call got a blurry stream
        val streamWidth = if (width <= 0) CAPTURE_WIDTH else width.coerceIn(120, MAX_PREVIEW_STREAM_WIDTH)

        // The active-stream counter, the marker write and the cleanup rm all happen under
        // streamMarkerMutex, and whoever brings the counter to zero removes the marker (two
        // overlapping streams can end in either order). Everything after the increment lives
        // inside one try/finally so cancellation between the increment and the script launch
        // cannot leak the counter.
        streamMarkerMutex.withLock {
            activeStreams.incrementAndGet()
        }
        // `cat` process once it is running: destroyed in the finally even when a cancellation
        // discarded the local handle (see the NonCancellable acquisition below)
        var startedProcess: TerminalProcess? = null
        try {
            // Two short privileged calls instead of one background script: the marker write is
            // synchronous (executeNow) so it has completed before this lock is released, then
            // the long-lived `cat` reader is started. `exec cat` replaces the shell so
            // destroying the process closes the only reader.
            // NonCancellable: `execute` is a blocking call, so a cancellation arriving while it
            // runs is only delivered when withContext returns - and would discard the process
            // handle that the caller's finally has to destroy. The handle is remembered in
            // startedProcess and destroyed in the outer finally; the cancellation itself is
            // re-checked right after the assignment.
            val process = withContext(NonCancellable + ioDispatcher) {
                streamMarkerMutex.withLock {
                    val marked = try {
                        shizukuTerminal.executeNow(
                            "sh",
                            "-c",
                            "[ -p $FIFO_PATH ] || mkfifo $FIFO_PATH 2>/dev/null; " +
                                "echo $streamWidth > $STREAM_PATH",
                        )
                        true
                    } catch (cancellation: CancellationException) {
                        // runCatching turned a cancelled flow into "not marked" and returned
                        // normally instead of propagating the cancellation
                        throw cancellation
                    } catch (throwable: Throwable) {
                        Timber.w(throwable, "Marking the virtual display stream failed")
                        false
                    }

                    if (!marked) {
                        null
                    } else {
                        try {
                            shizukuTerminal.execute("sh", "-c", "exec cat $FIFO_PATH")
                        } catch (cancellation: CancellationException) {
                            // the process may already have been started by the canned call: the
                            // caller's finally destroys it, so the CancellationException has to
                            // travel instead of becoming null (which leaked a cat holding the
                            // FIFO read end)
                            throw cancellation
                        } catch (throwable: Throwable) {
                            Timber.w(throwable, "Opening the virtual display FIFO failed")
                            null
                        }
                    }
                }
            }

            if (process == null) return@channelFlow

            startedProcess = process
            // Cancellation that arrived while the blocking call ran was deferred by the
            // NonCancellable block above; act on it now (the outer finally destroys the process)
            currentCoroutineContext().ensureActive()

            val input = process.output
            val frames = Channel<ByteArray>(Channel.CONFLATED)
            val lastFrameAt = AtomicLong(SystemClock.elapsedRealtime())

            val readerJob = launch(ioDispatcher) {
                try {
                    while (isActive) {
                        val frame = readStreamFrame(input) ?: break
                        lastFrameAt.set(SystemClock.elapsedRealtime())
                        frames.trySend(frame)
                    }
                } finally {
                    frames.close()
                }
            }

            // The host replays its last frame every 700 ms while the screen is static, so a long
            // silence means the host died or stopped encoding. A blocking read on the FIFO would
            // otherwise keep the stream (and the preview page's "live" state) alive forever on the
            // last frame; closing the channel ends the flow so the caller can fall back to polling
            // and detect that the display is gone.
            val watchdogJob = launch(ioDispatcher) {
                while (isActive) {
                    delay(STREAM_WATCHDOG_TICK_MS)

                    if (SystemClock.elapsedRealtime() - lastFrameAt.get() >= STREAM_IDLE_TIMEOUT_MS) {
                        frames.close()
                        runCatching { process.destroy() }
                        break
                    }
                }
            }

            try {
                // No frame in the window: not a streaming host (legacy jar) or the display is
                // frozen - end quietly so the caller falls back to the per-frame capture path
                val first = withTimeoutOrNull(STREAM_FIRST_FRAME_TIMEOUT_MS) {
                    frames.receiveCatching().getOrNull()
                } ?: return@channelFlow

                send(first)

                for (frame in frames) {
                    send(frame)
                }
            } finally {
                readerJob.cancel()
                watchdogJob.cancel()
                // Destroying the process closes the pipe end, which is what wakes a reader
                // blocked in read(): coroutine cancellation cannot interrupt a blocking
                // syscall, and close() alone may not unblock a concurrent read. Joining the
                // reader (bounded) gives the IO thread back before the next stream starts.
                runCatching { process.destroy() }
                runCatching { input.close() }
                withContext(NonCancellable) {
                    withTimeoutOrNull(READER_JOIN_TIMEOUT_MS) { readerJob.join() }
                }
            }
        } finally {
            // NonCancellable: when the caller cancels the flow the finally block runs in a
            // cancelled context, where a plain withContext would throw before telling the host
            // to stop streaming. Only the latest generation may remove the marker - a stale
            // flow finishing late must not cancel its successor's stream. Decrement first so
            // [clearStaleStreamMarker] never races with our own marker removal.
            withContext(NonCancellable + ioDispatcher) {
                streamMarkerMutex.withLock {
                    activeStreams.decrementAndGet()
                    val remaining = activeStreams.get()

                    // Whoever brings the counter to zero removes the marker, even when it is not
                    // the newest generation: two overlapping streams can end in either order, and
                    // the newest one finishing first skipped the rm because the older one was
                    // still counted - then the older one skipped it because it was not "latest",
                    // leaving the marker on disk while nothing was streaming (the host kept
                    // encoding into a FIFO nobody read, burning CPU until the display stopped).
                    // The counter also covers clearStaleStreamMarker's reservation, so a marker
                    // of a stream that is just starting up is never touched here.
                    if (remaining == 0) {
                        runCatching { shizukuTerminal.executeNow("sh", "-c", "rm -f $STREAM_PATH") }
                    }
                }

                // A process whose handle never reached the inner finally (cancelled between the
                // blocking start and the assignment - the local handle is dropped on the way
                // out) still has to be destroyed: otherwise its `cat` keeps the FIFO read end
                startedProcess?.let { p -> runCatching { p.destroy() } }
            }
        }
    }

    /** Reads one length-prefixed JPEG frame from the stream, or null on EOF / bad data. */
    private fun readStreamFrame(input: InputStream): ByteArray? {
        val header = ByteArray(4)
        if (!readFully(input, header)) return null

        val length = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)

        if (length <= 0 || length > MAX_STREAM_FRAME_BYTES) {
            // Say why the stream is being treated as ended: a desynchronised length (an fd
            // race or a torn frame) looked exactly like the host exiting
            Timber.w("Virtual display stream frame out of range: length=%d", length)
            return null
        }

        val frame = ByteArray(length)

        return if (readFully(input, frame)) frame else null
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        var consecutiveZeros = 0

        while (offset < buffer.size) {
            val read = runCatching { input.read(buffer, offset, buffer.size - offset) }.getOrDefault(-1)
            if (read < 0) return false

            // Some pipes / a concurrently closed stream return 0 instead of -1: adding it and
            // looping would spin this IO thread at 100% forever
            if (read == 0) {
                if (Thread.currentThread().isInterrupted) return false
                if (++consecutiveZeros > 64) return false
                continue
            }

            consecutiveZeros = 0
            offset += read
        }

        return true
    }

    /**
     * Deletes a `vdisplay.stream` request left behind by a process that was killed while
     * streaming.
     *
     * The host encodes and writes frames for as long as that file exists, into a FIFO nobody
     * reads: CPU and battery spent on a preview that is gone. Only called while this process is
     * not streaming itself - deleting the marker of a stream that is starting up now would stop
     * the live preview.
     */
    private suspend fun clearStaleStreamMarker() {
        streamMarkerMutex.withLock {
            if (activeStreams.get() > 0) return@withLock

            // Reserve a stream slot for the duration of the rm: a previewStream() starting right
            // after the check above used to have its fresh marker deleted by this rm, stopping
            // the live stream until its retry window.
            activeStreams.incrementAndGet()

            try {
                shizukuTerminal.executeNow("sh", "-c", "rm -f $STREAM_PATH")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Timber.w(throwable, "Clearing a stale virtual display stream request failed")
            } finally {
                activeStreams.decrementAndGet()
            }
        }
    }

    /**
     * Asks the host for one frame and streams the JPEG it writes.
     *
     * The frame must NOT travel back as a string through the Shizuku binder reply: a PNG of the
     * full-size display is megabytes, the binder transaction limit is ~1 MB, and the string
     * transport is what made the preview work exactly once (while the screen was still blank)
     * and fail forever once there was text on it. A process started through
     * [Terminal.execute] exposes its stdout as a pipe, so the image is read as raw bytes with
     * no such limit.
     */
    private suspend fun requestHostCapture(): ByteArray? {
        // 50 ms poll (was 100 ms): the request -> frame round trip is what a live preview
        // waits on; the host itself answers within ~30 ms, so a 100 ms granularity used to be
        // the largest single latency in the loop
        val script =
            "rm -f $PREVIEW_PATH; echo $CAPTURE_WIDTH > $CAPTURE_PATH; " +
                "i=0; while [ \$i -lt $CAPTURE_WAIT_CHECKS ]; do [ -s $PREVIEW_PATH ] && break; " +
                "sleep 0.05; i=\$((i+1)); done; [ -s $PREVIEW_PATH ] && cat $PREVIEW_PATH"

        return streamCommand(script, CAPTURE_TIMEOUT_MS)
    }

    /** Last resort for the legacy host: `screencap -d` writes a PNG that is streamed too. */
    private suspend fun captureWithScreencap(displayId: Int): ByteArray? {
        // One `screencap -d` is a `sh -c` spawn plus a multi-megabyte PNG written to
        // /data/local/tmp, while the preview asks for frames several times a second: the same
        // unchanged screen was captured, written and read back over and over. A capture younger
        // than [SCREENCAP_CACHE_MS] is reused instead.
        val cached = lastScreencap

        if (cached != null &&
            cached.displayId == displayId &&
            SystemClock.elapsedRealtime() - cached.at < SCREENCAP_CACHE_MS
        ) {
            return cached.bytes
        }

        val script =
            "rm -f $PREVIEW_PATH; screencap -d $displayId -p $PREVIEW_PATH 2>/dev/null; " +
                "[ -s $PREVIEW_PATH ] && cat $PREVIEW_PATH"

        val epoch = sessionEpoch.get()
        val bytes = streamCommand(script, SCREENCAP_TIMEOUT_MS)

        if (bytes != null && sessionEpoch.get() == epoch) {
            lastScreencap = ScreencapCache(SystemClock.elapsedRealtime(), displayId, bytes)
        }

        return bytes
    }

    /**
     * Runs [script] through the user service and returns its raw stdout bytes.
     *
     * The read is bounded by a deadline: a stuck pipe is unblocked by destroying the process,
     * because a blocking `read` does not react to coroutine cancellation.
     */
    private suspend fun streamCommand(script: String, timeoutMs: Long): ByteArray? = runCatching {
        val process = shizukuTerminal.execute("sh", "-c", script) ?: return@runCatching null

        var cancelReader: (() -> Unit)? = null

        try {
            val future = captureReaders.submit(Callable {
                runCatching { process.output.use { it.readBytes() } }.getOrNull()
            })
            cancelReader = { future.cancel(true) }

            // Polled with a short timeout instead of one blocking get(): a cancelled caller
            // (preview page left, MCP request timed out) used to stay parked for the whole
            // 6 s + 8 s fallback budget while holding captureMutex.
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            var bytes: ByteArray? = null

            while (true) {
                currentCoroutineContext().ensureActive()

                try {
                    bytes = future.get(POLL_STEP_MS, TimeUnit.MILLISECONDS)
                    break
                } catch (_: TimeoutException) {
                    if (SystemClock.elapsedRealtime() >= deadline) break
                }
            }

            bytes?.takeIf { it.isNotEmpty() }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable

            Timber.d(throwable, "Streaming virtual display capture failed")
            null
        } finally {
            // Cancel the blocked reader before closing the pipe and destroying the process:
            // closing an InputStream does not wake an in-progress read() on a lingering child.
            runCatching { cancelReader?.invoke() }
            runCatching { process.output.close() }
            runCatching { process.destroy() }
        }
    }.getOrElse { throwable ->
        if (throwable is CancellationException) throw throwable

        Timber.w(throwable, "Could not stream a virtual display capture")
        null
    }

    /** PNG or JPEG: whatever a capture produced has to start with one of those signatures. */
    private fun isImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false

        val png = bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        val jpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

        return png || jpeg
    }

    override suspend fun tap(x: Int, y: Int): Boolean = withContext(ioDispatcher) {
        // Read before the probe: a stop()+start() that happens while the id is being resolved
        // means this tap was meant for a display that is gone - injecting it into whatever now
        // owns that display id is exactly the "tap landed in another session" bug
        val epoch = sessionEpoch.get()

        // The display id is resolved *before* the action lock: [activeDisplayId] is a privileged
        // probe (a cached fast path, but a `cat` of the state file plus a host check when stale)
        // and it used to run inside the lock every tap took, so a replay waiting for the lock
        // waited on a status query as well
        val displayId = activeDisplayId() ?: return@withContext false

        actionMutex.withLock {
            if (sessionEpoch.get() != epoch) return@withLock false

            val result = executeNowCatching(
                "sh",
                "-c",
                // `2>&1` so the refusal lands in the output this call inspects: `input` exits 0
                // even for "No display found" / an injection exception
                "input -d $displayId tap $x $y 2>&1",
                what = "Tapping display $displayId failed",
            )

            result != null && !inputFailed(result)
        }
    }

    override suspend fun swipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Int,
    ): Boolean = withContext(ioDispatcher) {
        val epoch = sessionEpoch.get()

        val displayId = activeDisplayId() ?: return@withContext false

        actionMutex.withLock {
            if (sessionEpoch.get() != epoch) return@withLock false

            val result = executeNowCatching(
                "sh",
                "-c",
                "input -d $displayId swipe $fromX $fromY $toX $toY " +
                    "${durationMs.coerceIn(1, MAX_SWIPE_MS)} 2>&1",
                what = "Swiping display $displayId failed",
            )

            result != null && !inputFailed(result)
        }
    }

    /**
     * [Terminal.executeNow] with the failure logged and cancelled coroutines kept cancelled.
     *
     * `runCatching { … }.getOrNull()` swallowed the [CancellationException] the suspension point
     * throws: a replay that was stopped mid-step went on to run the rest of its batch and
     * reported a failed step instead of a cancellation.
     */
    private suspend fun executeNowCatching(vararg command: String, what: String): TerminalResult? = try {
        shizukuTerminal.executeNow(*command)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Timber.w(throwable, what)

        null
    }

    /**
     * Whether an `input` call was refused.
     *
     * The exit code of `input` is 0 even when it injected nothing (a display id that no longer
     * exists, a bad argument), so the shell output has to be read as well - otherwise every tap
     * on a display whose host had died reported success.
     */
    private fun inputFailed(result: TerminalResult): Boolean {
        if (!result.isSuccessful) return true

        val text = result.output + "\n" + result.errorOutput

        return INPUT_FAILURE_MARKERS.any { marker -> text.contains(marker) }
    }

    override suspend fun perform(actions: List<VirtualDisplayAction>): Boolean =
        performDetailed(actions).ok

    override suspend fun performDetailed(
        actions: List<VirtualDisplayAction>,
    ): VirtualDisplayUseCase.PerformResult = withContext(ioDispatcher) {
        if (actions.isEmpty()) {
            return@withContext VirtualDisplayUseCase.PerformResult(
                ok = false,
                reason = NO_STEPS_REASON,
            )
        }

        // Read before the display id: the id comes from a privileged probe that can take a
        // while, and reading the session generation *after* it meant a stop()+start() that
        // happened in between was invisible - the batch was built for the previous session and
        // still injected into the display id it had resolved (the generation check below only
        // compares what it saw after the probe, so it matched)
        val epoch = sessionEpoch.get()

        // Resolved before the action lock, like the single-step calls: the probe is privileged
        // work that has nothing to do with the steps and must not be paid while holding the lock
        // a replay and a manual tap share
        val displayId = activeDisplayId() ?: return@withContext VirtualDisplayUseCase.PerformResult(
            ok = false,
            reason = NO_DISPLAY_REASON,
        )

        actionMutex.withLock {
            // Session this batch belongs to: stop()/start() bump it, so steps that were queued
            // for a display that no longer exists are dropped instead of being injected into
            // whatever owns that display id now
            if (sessionEpoch.get() != epoch) {
                return@withLock VirtualDisplayUseCase.PerformResult(
                    ok = false,
                    reason = SESSION_LOST_REASON,
                )
            }

            // Non-wait steps are batched into one shell invocation (twenty steps used to be
            // twenty binder round trips and twenty process spawns), but waits are honoured by
            // the caller with a coroutine delay. Sleeping inside the shell script exceeded the
            // 5 s budget of one privileged call, so any recorded sequence with a pause in it -
            // replaying a recording is full of them - failed as a whole.
            var allOk = true
            var ranAny = false
            var ranSteps = 0
            var failedSteps = 0
            var skippedSteps = 0
            val skipReasons = ArrayList<String>(MAX_SKIP_REASONS)
            val batch = ArrayList<String>(MAX_BATCH_STEPS)

            // Executable steps queued in [batch], counted when the batch really ran: a step used
            // to be counted as "ran" the moment it was queued, whether it was executed or not
            var batchSteps = 0

            // Total time this call has spent sleeping in `wait` steps. Bounded by
            // [MAX_SCRIPT_WAIT_MS]: the waits run while actionMutex is held, so a script asking
            // for minutes of pauses pinned every other input call of the app. A caller with a
            // longer script (playback) slices it into batches that fit this budget.
            var totalWaitMs = 0L
            var waitBudgetExhausted = false

            // Wait time the script asked for and did not get: a `wait` longer than the longest
            // step the executor honours, and the pauses left over when the budget ran out
            var droppedWaitMs = 0L

            // The session changed under this call: the rest of the script must not run
            var sessionLost = false

            // Estimated cost of the steps collected in [batch]: every step is a process of its
            // own (see BATCH_STEP_COST_MS / BATCH_START_COST_MS), and a batch is cut before its
            // estimate crosses [MAX_BATCH_MILLIS] - the deadline of one executeNow call
            var batchCostMs = 0L

            // Why a step was dropped, kept once per reason so the result can say it
            fun skip(reason: String) {
                skippedSteps++

                if (skipReasons.size < MAX_SKIP_REASONS && !skipReasons.contains(reason)) {
                    skipReasons.add(reason)
                }
            }

            suspend fun flushBatch() {
                if (batch.isEmpty()) return

                // Re-verified before every batch: a stop/restart while the previous batches ran
                // means this one was built for a display id that is nobody's any more (or that
                // belongs to a new session), and `input` exits 0 for a display that is not there
                val liveDisplayId = knownDisplayId

                if (sessionEpoch.get() != epoch || (liveDisplayId != null && liveDisplayId != displayId)) {
                    Timber.w(
                        "Dropping %d display step(s): the session of display %d is over",
                        batch.size,
                        displayId,
                    )

                    sessionLost = true
                    allOk = false
                    batch.clear()
                    batchSteps = 0
                    batchCostMs = 0L

                    return
                }

                val script = buildString {
                    append("D=").append(displayId).append('\n')
                    append("VD_FAIL=0\n")

                    batch.forEach { line ->
                        append("( ").append(line).append(" ) || { VD_FAIL=1; echo $STEP_FAIL_MARKER; }\n")
                    }

                    append("echo VD_ACTIONS_DONE fail=\$VD_FAIL")
                }

                val stepsInBatch = batchSteps

                // Cancellation is rethrown, not reported as a failed step: a stopped replay used
                // to keep going through the rest of its batch and blame the step
                val output = executeNowCatching(
                    "sh",
                    "-c",
                    script,
                    what = "Running ${batch.size} display action(s) failed",
                )?.output

                val ok = output != null &&
                    // The trailing marker covers the exit codes. `am start` prints its own
                    // "Error: Activity class ... does not exist" / "Permission Denial" and can
                    // still exit 0, so its output is bracketed by markers and judged on its own:
                    // a `text` step may legitimately contain those words, and only the start
                    // region is checked for them (see startAttemptOk)
                    batchOutputOk(output) &&
                    parseStartAttempts(output).all { attempt -> startAttemptOk(displayId, attempt) }

                // Every step of the batch prints its own VD_STEP_FAIL line when it fails. Without
                // counting them, a batch whose steps all failed reported as many "ran" steps as
                // one that worked - ranSteps was incremented when the step was queued.
                val failed = output?.let { text -> countStepFailures(text) }?.coerceAtMost(stepsInBatch)
                    ?: stepsInBatch

                failedSteps += failed
                ranSteps += stepsInBatch - failed

                if (!ok) allOk = false
                ranAny = true
                batch.clear()
                batchSteps = 0
                batchCostMs = 0L
            }

            actions.forEach { action ->
                // The wait budget is spent (or the session ended): the remaining steps are not
                // executed and the call reports a failure instead of silently claiming the whole
                // script ran
                if (waitBudgetExhausted || sessionLost) {
                    skip(
                        if (sessionLost) SESSION_LOST_REASON else WAIT_BUDGET_REASON,
                    )

                    return@forEach
                }

                if (action is VirtualDisplayAction.Wait) {
                    val remaining = MAX_SCRIPT_WAIT_MS - totalWaitMs

                    if (remaining <= 0L) {
                        waitBudgetExhausted = true
                        allOk = false
                        droppedWaitMs += action.millis.coerceIn(0L, MAX_WAIT_MS)
                        skip(WAIT_BUDGET_REASON)
                        Timber.w("Script wait budget of %d ms exhausted, dropping the remaining steps", MAX_SCRIPT_WAIT_MS)

                        return@forEach
                    }

                    flushBatch()
                    ranAny = true

                    // The batch before this pause proved the session is gone: sleeping would only
                    // make the caller wait for a display that no longer exists before the rest of
                    // the script is reported as dropped
                    if (sessionLost) {
                        skip(SESSION_LOST_REASON)
                        droppedWaitMs += action.millis.coerceIn(0L, MAX_WAIT_MS)

                        return@forEach
                    }

                    // Bounded per step and in total: the wait runs while actionMutex is held, so
                    // a script (or a corrupted recording) asking to sleep for hours pinned every
                    // other input call of the app. What had to be cut is reported back
                    // (droppedWaitMs): a replay that ran faster than recorded used to look like a
                    // faithful one
                    val pause = minOf(action.millis.coerceIn(0L, MAX_WAIT_MS), remaining)

                    droppedWaitMs += (action.millis - pause).coerceAtLeast(0L)

                    totalWaitMs += pause
                    delay(pause)
                } else {
                    val line = action.toShellCommand()

                    if (line == null) {
                        // Unknown/illegal step: reported instead of silently vanishing (the
                        // script parser drops typos, a programmatic caller gets the count back)
                        skip("${action::class.simpleName} step dropped (not a runnable step)")

                        return@forEach
                    }

                    // Every input/am command spawns its own process (~0.3 s, `am start` waits for
                    // the activity so it is closer to 1.5 s). executeNow gives up after 5 s, so
                    // the batch is cut on the *estimated* cost of its steps. The previous check
                    // compared MAX_BATCH_MILLIS with the wall clock of the batch that was still
                    // being assembled (a few microseconds), so it never fired and a long sequence
                    // of steps in one batch timed out as a whole.
                    val costMs = if (action is VirtualDisplayAction.Start) BATCH_START_COST_MS else BATCH_STEP_COST_MS

                    // A swipe blocks for its own duration: without counting it a batch could ask
                    // the shell to sleep for more than the 5 s deadline of the call
                    val swipeMs = (action as? VirtualDisplayAction.Swipe)
                        ?.durationMs
                        ?.coerceIn(0, MAX_SWIPE_MS) ?: 0

                    val totalCostMs = costMs + swipeMs

                    if (batch.isNotEmpty() && (
                            batch.size >= MAX_BATCH_STEPS ||
                                batchCostMs + totalCostMs > MAX_BATCH_MILLIS
                            )
                    ) {
                        flushBatch()
                    }

                    if (sessionLost) {
                        skip(SESSION_LOST_REASON)

                        return@forEach
                    }

                    batch.add(line)
                    batchSteps++
                    batchCostMs += totalCostMs
                }
            }

            flushBatch()

            Timber.d(
                "Performed %d display action(s), %d failed, %d skipped",
                ranSteps,
                failedSteps,
                skippedSteps,
            )

            val ok = ranAny && allOk

            // The first cause that matters wins: the display going away explains a dropped tail
            // better than the wait budget, and the budget better than a single failing step. The
            // old order had the same branches but a script that lost its session *and* never ran
            // a step reported "no step could be run" instead of the session loss.
            var reason: String? = null

            if (!ok) {
                reason = when {
                    sessionLost -> SESSION_LOST_REASON
                    waitBudgetExhausted -> WAIT_BUDGET_REASON
                    failedSteps > 0 || !allOk -> STEP_FAILED_REASON
                    else -> NO_STEP_RAN_REASON
                }
            }

            VirtualDisplayUseCase.PerformResult(
                ok = ok,
                ranSteps = ranSteps,
                failedSteps = failedSteps,
                skippedSteps = skippedSteps,
                waitBudgetExhausted = waitBudgetExhausted,
                droppedWaitMs = droppedWaitMs,
                reason = reason,
                skipReasons = skipReasons.toList(),
            )
        }
    }

    /**
     * One bracketed `am start` step of a batch: its exit code, its own output and whether the
     * host fallback (writing the component to [LAUNCH_PATH]) was used.
     */
    private data class StartAttempt(
        val component: String,
        val exitCode: Int?,
        val output: String,
        val fallback: Boolean,
    )

    /** Every `am start` region of a batch output, in order. */
    private fun parseStartAttempts(output: String): List<StartAttempt> {
        val attempts = ArrayList<StartAttempt>()
        var component: String? = null
        var exitCode: Int? = null
        var fallback = false
        val body = StringBuilder()

        for (line in output.lineSequence()) {
            if (line.contains(START_BEGIN_MARKER)) {
                component = line.substringAfter(START_BEGIN_MARKER).trim().trim('\'')
                exitCode = null
                fallback = false
                body.setLength(0)

                continue
            }

            val current = component

            if (current == null) continue

            if (line.contains(START_END_MARKER)) {
                exitCode = line.substringAfter("rc=").trim().toIntOrNull()
                attempts.add(StartAttempt(current, exitCode, body.toString(), fallback))
                component = null

                continue
            }

            if (line.contains(START_FALLBACK_MARKER)) fallback = true

            body.append(line).append('\n')
        }

        return attempts
    }

    /** The part of a batch output that was not produced by an `am start` step. */
    private fun nonStartOutput(output: String): String = buildString {
        var inStart = false

        for (line in output.lineSequence()) {
            when {
                line.contains(START_BEGIN_MARKER) -> inStart = true
                line.contains(START_END_MARKER) -> inStart = false
                !inStart -> append(line).append('\n')
            }
        }
    }

    /**
     * Whether the exit codes (and the shell errors that do not show up in them) of a batch are
     * clean. The `am start` regions are excluded: they are judged by [startAttemptOk].
     */
    private fun batchOutputOk(output: String): Boolean {
        if (!output.contains(ACTIONS_DONE_OK)) return false

        val rest = nonStartOutput(output)

        return INPUT_FAILURE_MARKERS.none { marker -> rest.contains(marker) }
    }

    /**
     * How many steps of a batch reported a failure: every step prints its own [STEP_FAIL_MARKER]
     * line, so the count is the number of those lines (a step's own output is on separate lines,
     * and the marker is only ever echoed by the batch script itself).
     */
    private fun countStepFailures(output: String): Int =
        output.lineSequence().count { line -> line.trim() == STEP_FAIL_MARKER }

    /**
     * Whether one `am start` step really started its activity.
     *
     * A refused `am start` (which exits non-zero or prints "Error:" / "Permission Denial" while
     * exiting 0) hands the component to the host through [LAUNCH_PATH]. The host calls
     * `startActivity` from its own context and only reports in its own log, so a failed fallback
     * looked exactly like a success. The only proof is the activity list of the display.
     */
    private suspend fun startAttemptOk(displayId: Int, attempt: StartAttempt): Boolean {
        if (attempt.exitCode == 0) {
            return !attempt.output.contains("Error:") && !attempt.output.contains("Permission Denial")
        }

        if (attempt.exitCode == null || !attempt.fallback) return false

        Timber.w(
            "am start of %s on display %d was refused (exit %s), checking the host fallback",
            attempt.component,
            displayId,
            attempt.exitCode.toString(),
        )

        return verifyActivityOnDisplay(displayId, attempt.component)
    }

    /**
     * Whether [component] is on [displayId], read from `dumpsys activity activities`.
     *
     * Only the simple class name is matched: the dump spells the component in several ways
     * (`pkg/.Activity`, `pkg/pkg.Activity`), but the class name is the same in all of them.
     */
    private suspend fun verifyActivityOnDisplay(displayId: Int, component: String): Boolean {
        val simpleName = component.substringAfter('/').substringAfterLast('.')

        // Nothing to look for: do not invent a failure
        if (simpleName.isEmpty()) return true

        // `grep -E` treats `.` and `$` as metacharacters: a nested activity like Main$Inner
        // never matched and the fallback reported failure even after a successful launch.
        val escapedName = simpleName
            .replace("\\", "\\\\")
            .replace(".", "\\.")
            .replace("$", "\\$")
            .replace("[", "\\[")
            .replace("]", "\\]")
            .replace("+", "\\+")
            .replace("?", "\\?")
            .replace("(", "\\(")
            .replace(")", "\\)")
            .replace("|", "\\|")
            .replace("^", "\\^")
            .replace("*", "\\*")
            .replace("{", "\\{")
            .replace("}", "\\}")

        val result = executeNowCatching(
            "sh",
            "-c",
            "dumpsys activity activities 2>/dev/null | " +
                "grep -E '^[[:space:]]*Display #|$escapedName'",
            what = "Verifying $component on display $displayId failed",
        ) ?: return false

        if (result.output.isBlank()) return false

        return parseActivityOnDisplay(result.output, displayId, simpleName)
    }


    private fun VirtualDisplayAction.toShellCommand(): String? = when (this) {
        is VirtualDisplayAction.Tap -> "input -d \$D tap $x $y"

        is VirtualDisplayAction.Swipe ->
            "input -d \$D swipe $fromX $fromY $toX $toY ${durationMs.coerceIn(1, MAX_SWIPE_MS)}"

        is VirtualDisplayAction.Key -> {
            // Only a plain key name/code: `input` takes one token here, and anything else
            // would be a second command. `KEYCODE_BACK`, `back` and `BACK` are the same step.
            val key = normalized()

            if (key.matches(KEY_PATTERN)) "input -d \$D keyevent $key" else null
        }

        is VirtualDisplayAction.Text -> {
            // `input` handles single quotes, so the usual `'\''` dance is enough
            val escaped = text.replace("'", "'\\''")

            // `input text` runs the argument through String.format: a literal `%` is expanded
            // there (`100%` was dropped and `%s` became a space), so it has to be doubled - but
            // only for the `input` spellings, the clipboard must get the text as it is
            val escapedInput = text.replace("%", "%%").replace("'", "'\\''")

            // `input text` only accepts printable ASCII. Both branches end in the same fallback
            // ladder: try the direct `input text` first when the text is plain ASCII (one call),
            // and fall back to the clipboard + paste key when it fails (`input` refuses some
            // strings even when ASCII: a leading '-', a missing focus, a vendor `input` that is
            // not the AOSP one). Non-ASCII text skips the direct call - `input text` would drop
            // or mangle those characters - and goes clipboard first, with the ASCII-only
            // attempt as the very last resort.
            when {
                escaped.isEmpty() -> null

                text.all { character -> character.code in 0x20..0x7E } ->
                    "input -d \$D text '$escapedInput' || " +
                        "((cmd clipboard set-text '$escaped' >/dev/null 2>&1 || " +
                        "cmd clipboard set-primary-clip '$escaped' >/dev/null 2>&1) && " +
                        "input -d \$D keyevent 279)"

                else ->
                    "(cmd clipboard set-text '$escaped' >/dev/null 2>&1 || " +
                        "cmd clipboard set-primary-clip '$escaped' >/dev/null 2>&1) && " +
                        "input -d \$D keyevent 279 || input -d \$D text '$escapedInput'"
            }
        }

        is VirtualDisplayAction.Start -> {
            if (component.matches(COMPONENT_PATTERN)) {
                // The component is single-quoted: a `$` inside a nested class name would
                // otherwise be expanded by the shell. If `am start --display` is refused (some
                // ROMs restrict it), ask the host to do it from its shell context instead.
                // NEW_TASK | MULTIPLE_TASK: a singleTask/singleInstance app already open on
                // the phone must not have its phone task brought to front (that is what made
                // the phone jump to the app while it was being opened on the hidden display)
                //
                // The output is bracketed by markers instead of being discarded: only that
                // region is judged for "Error:" / "Permission Denial" (a `text` step may
                // legitimately contain those words), and when `am start` was refused the
                // fallback is checked afterwards - the host only reports in its own log, so a
                // refused start used to count as a success (see startAttemptOk).
                "{ echo $START_BEGIN_MARKER '$component'; " +
                    "am start --display \$D -f 0x10800000 -n '$component' 2>&1; __vdrc=\$?; " +
                    "if [ \$__vdrc -ne 0 ]; then echo '$component' > $LAUNCH_PATH; sleep 0.4; " +
                    "echo $START_FALLBACK_MARKER; fi; echo $START_END_MARKER rc=\$__vdrc; }"
            } else {
                null
            }
        }

        // Handled by perform (delay), never embedded in a shell batch
        is VirtualDisplayAction.Wait -> null
    }

    override suspend fun stop(): VirtualDisplayUseCase.StopResult {
        // Raised before waiting for the lock: a start() that is holding it (deploy + probe +
        // host start, ~10-15 s) gives up at its next stage boundary, so this call does not have
        // to wait for the whole start. The failure keeps the sessions from interleaving. The
        // generation is bumped as well, which is what makes that hold for a start that takes
        // longer than [STOP_REQUEST_TTL_MS]: it compares the generation it entered with, not an
        // expiring timestamp.
        requestStop()

        // tryLock in a bounded loop rather than withTimeoutOrNull { lock() }: a timeout that
        // races the acquisition can report "timed out" while the mutex is already ours, and the
        // lifecycle lock is not one to leak - the next start/stop would never run again.
        // Nothing is held while waiting, so a cancelled stop() leaves no state behind.
        val deadline = SystemClock.elapsedRealtime() + STOP_WAIT_MS
        var acquired = false

        try {
            while (true) {
                if (lifecycleMutex.tryLock()) {
                    acquired = true

                    break
                }

                if (SystemClock.elapsedRealtime() >= deadline) break

                delay(STOP_WAIT_POLL_MS)
            }
        } catch (cancellation: CancellationException) {
            // The stop request raised above must not linger: a cancelled stop (leaving the
            // preview page while a start holds the lock) left pendingStopRequestAt set and made
            // the next start within 10 s immediately fail with «cancelled by a stop request».
            clearStopRequest()
            throw cancellation
        }

        if (!acquired) {
            // Whoever holds the lock has been told to stop and unwinds itself (see
            // [stopGeneration]). This used to return Unit, so the caller was told the display had
            // stopped while a start was still deploying a host. Instead of guessing, wait a
            // little for the state file to disappear and report what really happened.
            Timber.w("Stop request timed out waiting for the lifecycle lock, the running start unwinds it")

            val confirmed = withContext(ioDispatcher) { confirmHostGone() }

            // Always clear: the timestamp only exists to cancel the start that was holding the
            // lock, and that start has already unwound. Leaving it behind made a restart()
            // (stop -> start) inside STOP_REQUEST_TTL_MS stop the new display and report
            // "start cancelled" even though the user asked for a restart.
            clearStopRequest()

            return if (confirmed) {
                VirtualDisplayUseCase.StopResult.HandedOff
            } else {
                VirtualDisplayUseCase.StopResult.TimedOut
            }
        }

        try {
            // Teardown must finish even when the caller is cancelled (preview page destroyed,
            // MCP request disconnected): a cancellation mid-stopLocked used to skip stopHost(),
            // leaving the hidden display and its shell host running while the UI said stopped.
            withContext(NonCancellable + ioDispatcher) { stopLocked() }
        } finally {
            clearStopRequest()
            lifecycleMutex.unlock()
        }

        return VirtualDisplayUseCase.StopResult.Released
    }

    /**
     * Waits a bounded time for the host to be gone, for the stop that could not take the lock.
     *
     * The in-flight start releases the display at its next stage boundary (or right after it);
     * the state file disappearing is the observable proof of that.
     */
    private suspend fun confirmHostGone(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + STOP_HANDOFF_CONFIRM_MS

        while (true) {
            if (probeState() == StateProbe.None) return true

            if (SystemClock.elapsedRealtime() >= deadline) return false

            delay(STOP_WAIT_POLL_MS)
        }
    }

    /**
     * Releases the display and everything that belongs to its session.
     *
     * Called with [lifecycleMutex] held (from [stop], and from [start] when a stop arrived
     * while it was holding the lock), so it must never take that lock itself.
     */
    private suspend fun stopLocked() {
        // A recording finalization that [finishLogRecordingIfActive] started on the maintenance
        // scope has to be over before this stop saves the recording itself: two concurrent
        // stops on the same session would save it twice (or lose one)
        awaitRecordingFinished()

        // The display's own log recording belongs to the display session: finish and save
        // it before the session is torn down so nothing stays half-open (and a restart
        // starts a fresh session instead of appending to the old file)
        try {
            virtualDisplayLogRecorder.stop()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Failed to finish virtual display log recording on stop")
        }

        // A step recording belongs to the display session too (UI stop already did this,
        // MCP stop/restart did not, so clicks of the next session were appended to a
        // recording bound to a dead display)
        try {
            if (virtualDisplayRecorder.isRecording()) virtualDisplayRecorder.cancel()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Failed to cancel virtual display step recording on stop")
        }

        // After a process restart the display id is only in the state file: probe it so the
        // task cleanup below still finds the display's tasks
        val stoppedDisplayId = knownDisplayId
            ?: runCatchingCancellable { (probeState() as? StateProbe.Running)?.displayId }.getOrNull()

        knownDisplayId = null
        knownDisplayIdVerifiedAt = 0L
        // A script that is still running must not inject into whatever display takes this
        // id next
        sessionEpoch.incrementAndGet()
        knownSize = null
        sizeProbedFor = null
        logWindowVisible = false
        lastLogWindowProbe = null
        // The window that was launched on this display is gone with it: leaving its nonce
        // published meant the exported log window activity still accepted an intent naming a
        // display session that no longer exists
        logWindowNonce = ""
        clearLogWindowNonces()
        hostCaptureBlockedUntil = 0L
        captureFailures = 0
        hostSuspectDead = false
        lastEmptyStateAt = SystemClock.elapsedRealtime()

        // The cached screencap frame belongs to the display that is being torn down: a
        // multi-megabyte PNG kept alive, and (worse) a frame that a new session's first
        // poll could still be served from if the display id happened to be reused. Under
        // [captureMutex] so an in-flight capture cannot re-publish a pre-stop frame.
        captureMutex.withLock {
            lastScreencap = null
        }

        // Apps left open on the display would be reparented onto the phone's screen when
        // the display is released: finish them first so nothing jumps in front of the user
        stoppedDisplayId?.let { displayId ->
            runCatchingCancellable { finishTasksOnDisplay(displayId) }
        }

        // Close the log window BEFORE the display goes away. When the display is removed
        // first, the system reparents its task onto the main display and the log page
        // flashes up in front of the user.
        runCatching {
            context.sendBroadcast(
                Intent(VirtualDisplayUseCase.ACTION_STOPPING).setPackage(context.packageName),
            )
        }

        // Stopping must work even when Shizuku went away: touching the stop file is the
        // only way to release a display whose host is still alive, and the state file has
        // to be cleared either way so the next start does not adopt a ghost display.
        runCatchingCancellable { stopHost() }

        lastEmptyStateAt = SystemClock.elapsedRealtime()
    }

    private suspend fun deployHost(asset: String, jarPath: String): String? {
        // Reading the asset used to be able to throw straight out of start(): a broken APK
        // (missing asset, read error) crashed the caller instead of failing the start with a
        // message. The bytes and their hash are cached for the process as well - every start
        // read and hashed the whole jar again
        val host = assetBytes(asset) ?: return "could not read $asset from the app's assets"

        val bytes = host.first
        val localHash = host.second

        // Compare content, not only size: a rebuild that happens to keep the same byte count
        // (a comment tweak in VdMain) used to leave the old jar deployed on the device
        var remoteHash = runCatchingCancellable {
            shizukuTerminal.executeNow("sh", "-c", "sha256sum $jarPath 2>/dev/null")
                .output
                .trim()
                .substringBefore(' ')
        }.getOrNull().orEmpty()

        if (SHA256_HEX_PATTERN.matches(remoteHash)) {
            if (remoteHash.equals(localHash, ignoreCase = true)) return null
        } else {
            // Toybox without sha256sum: fall back to md5 of the content, never to file size
            // alone (a same-size rebuild or a truncated file would otherwise stay deployed).
            val localMd5 = runCatching {
                java.security.MessageDigest.getInstance("MD5").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
            }.getOrNull().orEmpty()

            if (localMd5.isNotEmpty()) {
                remoteHash = runCatchingCancellable {
                    shizukuTerminal.executeNow("sh", "-c", "md5sum $jarPath 2>/dev/null")
                        .output
                        .trim()
                        .substringBefore(' ')
                }.getOrNull().orEmpty()

                if (remoteHash.equals(localMd5, ignoreCase = true)) return null
            }
        }

        // One argument through `echo`: the Shizuku user service splits its argument string on a
        // unit separator, so raw binary would not survive the transport
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)

        val tmpPath = "$jarPath.tmp"
        val result = try {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "echo '$encoded' | base64 -d > $tmpPath && " +
                    "[ \"\$(wc -c < $tmpPath)\" = \"$bytes.size\" ] && " +
                    "mv -f $tmpPath $jarPath && chmod 644 $jarPath && wc -c < $jarPath",
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Deploying $asset failed")
            runCatchingCancellable { shizukuTerminal.executeNow("sh", "-c", "rm -f $tmpPath") }

            return throwable.localizedMessage ?: "Could not write the virtual display host"
        }

        return if (result.output.trim().toIntOrNull() == bytes.size) {
            null
        } else {
            runCatchingCancellable { shizukuTerminal.executeNow("sh", "-c", "rm -f $tmpPath") }

            "Could not write $jarPath (${result.errorOutput.take(200)})"
        }
    }

    /**
     * Keeps a requested geometry only when it is `WxH` or `WxH@DPI` within sane bounds; null
     * otherwise. The format regex alone accepted 99999x99999, which made the host OOM in
     * ImageReader.newInstance and die before reporting a display id.
     */
    private fun sanitizeSize(size: String?): String? {
        val trimmed = size?.trim() ?: return null
        if (!SIZE_PATTERN.matches(trimmed)) return null

        val parts = trimmed.split('x', '@')
        val width = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val height = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val dpi = parts.getOrNull(2)?.toIntOrNull()

        if (width !in MIN_SIZE..MAX_SIZE || height !in MIN_SIZE..MAX_SIZE) return null
        if (width.toLong() * height > MAX_PIXELS) return null
        if (dpi != null && dpi !in MIN_DPI..MAX_DPI) return null

        return trimmed
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(digest.size * 2)

        // A Formatter per byte ("%02x".format) cost tens of thousands of allocations per
        // start(); the jar is hashed on every deploy check
        for (index in digest.indices) {
            val value = digest[index].toInt() and 0xFF
            hex[index * 2] = HEX_DIGITS[value ushr 4]
            hex[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }

        return String(hex)
    }

    /**
     * Bytes of [asset] plus their SHA-256, cached for the process.
     *
     * Null when the asset could not be read. It used to throw out of the caller
     * ([deployHost] -> [start]): a broken APK crashed the start instead of reporting a failure,
     * and the whole jar was re-read and re-hashed on every start.
     */
    private fun assetBytes(asset: String): Pair<ByteArray, String>? {
        cachedAsset?.let { (name, value) -> if (name == asset) return value }

        val bytes = runCatching {
            context.assets.open(asset).use { input ->
                ByteArrayOutputStream(32 * 1024).also { output -> input.copyTo(output) }.toByteArray()
            }
        }.onFailure { Timber.w(it, "Reading the $asset host from the assets failed") }
            .getOrNull() ?: return null

        val value = bytes to sha256Hex(bytes)

        cachedAsset = asset to value

        return value
    }

    private suspend fun startHost(jarPath: String, size: String?): Int? {
        // Both spellings of the class path are set on purpose: the environment variable is what
        // the original host relied on, while `-Djava.class.path` is the documented app_process
        // option. A runtime that ignores one honours the other, and a host that cannot find
        // vd.VdMain aborts inside ART instead of reporting an error we could read.
        val started = executeNowCatching(
            "sh",
            "-c",
            "rm -f $STATE_PATH $LOG_PATH $STOP_PATH $CAPTURE_PATH $PREVIEW_PATH $LAUNCH_PATH $STREAM_PATH; " +
                "CLASSPATH=$jarPath setsid app_process -Djava.class.path=$jarPath " +
                "/system/bin vd.VdMain --serve" + (size?.let { " --size=$it" } ?: "") + " " +
                "> $LOG_PATH 2>&1 < /dev/null & echo STARTED",
            what = "Starting the virtual display host failed",
        )

        if (started == null || !started.output.contains("STARTED")) {
            Timber.w("Virtual display host did not start: ${started?.errorOutput}")

            return null
        }

        // Wait inside the shell: one privileged call instead of a binder round trip every
        // 250 ms (up to 60 of them), and the wait happens in the shell process rather than in
        // a coroutine that has to wake up repeatedly
        val waited = executeNowCatching(
            "sh",
            "-c",
            "i=0; while [ \$i -lt $MAX_STATE_CHECKS ]; do " +
                "if [ -s $STATE_PATH ]; then break; fi; " +
                "if ! pgrep -f 'vd[.]VdMai[n]' > /dev/null 2>&1; then echo HOST_GONE; break; fi; " +
                "sleep 0.2; i=\$((i+1)); done; cat $STATE_PATH 2>/dev/null",
            what = "Waiting for the virtual display state failed",
        )

        val displayId = parseHostDisplayId(waited?.output) ?: executeNowCatching(
            // The in-shell wait can still hit the binder deadline on a slow start (jar deploy +
            // app_process boot): the detached host keeps running and writes its state right
            // after. Ask once more instead of reporting a failure for a display that is up.
            "sh",
            "-c",
            "cat $STATE_PATH 2>/dev/null",
            what = "Reading the virtual display state failed",
        )?.let { state -> parseHostDisplayId(state.output) }

        return displayId
    }

    private fun parseHostDisplayId(output: String?): Int? = output
        ?.lineSequence()
        ?.firstOrNull { it.startsWith("display=") }
        ?.removePrefix("display=")
        ?.trim()
        ?.toIntOrNull()

    @Volatile
    private var logWindowNonce: String = ""

    /**
     * Nonces of log windows that may still be alive on the current display.
     *
     * Rolling back `logWindowNonce` on a failed `showOnDisplay` used to make a window that had
     * already received the new nonce (or an older window still showing the previous one) fail
     * `isLogWindowNonceValid` and finish itself on the next configuration change. Keeping the
     * last few nonces valid makes the check tolerant of that rollback edge while still rejecting
     * nonces from earlier display sessions (cleared by [clearLogWindowNonces]).
     */
    @Volatile
    private var validLogWindowNonces: Set<String> = emptySet()

    private val logWindowNonceLock = Any()

    private fun rememberLogWindowNonce(nonce: String) {
        if (nonce.isEmpty()) return

        synchronized(logWindowNonceLock) {
            val updated = LinkedHashSet(validLogWindowNonces)
            updated.add(nonce)
            while (updated.size > 4) {
                updated.remove(updated.iterator().next())
            }
            validLogWindowNonces = updated
        }
    }

    private fun clearLogWindowNonces() {
        synchronized(logWindowNonceLock) {
            validLogWindowNonces = emptySet()
        }
    }

    override fun isLogWindowNonceValid(nonce: String?): Boolean =
        nonce != null && nonce.isNotEmpty() && nonce in validLogWindowNonces

    private suspend fun showOnDisplay(displayId: Int, filter: VirtualDisplayFilter): Boolean {
        val nonce = UUID.randomUUID().toString()
        // Publish the nonce before `am start`: the window validates the intent it receives
        // against it. The previous nonce stays valid too, so a rollback on failure cannot make
        // an already-launched window kill itself.
        val previousNonce = logWindowNonce
        logWindowNonce = nonce
        rememberLogWindowNonce(nonce)

        val started = try {
            val command = mutableListOf(
                "am",
                "start",
                "--display",
                displayId.toString(),
                "-n",
                "${context.packageName}/$LOGS_ACTIVITY",
                "--es",
                VirtualDisplayFilter.EXTRA_NONCE,
                nonce,
            )

            if (filter.levels.isNotEmpty()) {
                // Sorted so two identical filters always produce the same command
                command.addAll(
                    listOf("--es", VirtualDisplayFilter.EXTRA_LEVELS, filter.levels.sorted().joinToString(",")),
                )
            }

            filter.query?.takeIf { it.isNotEmpty() }?.let { query ->
                command.addAll(listOf("--es", VirtualDisplayFilter.EXTRA_QUERY, query))
            }

            command.addAll(listOf("--ez", VirtualDisplayFilter.EXTRA_CASE_SENSITIVE, filter.caseSensitive.toString()))

            val result = shizukuTerminal.executeNow(*command.toTypedArray())

            // The exit code alone is not an answer: `am start` refuses with "Error: Activity not
            // started" / "Permission Denial: ..." on stdout while still exiting 0 on several
            // Android versions, which made a window that never appeared count as shown
            val output = result.output + "\n" + result.errorOutput
            val refused = output.contains("Error:") || output.contains("Permission Denial")

            result.isSuccessful && !refused
        } catch (cancellation: CancellationException) {
            // Never swallow cancellation: a cancelled start/update must unwind, not run
            // rollback side effects on a display that is being released.
            throw cancellation
        } catch (throwable: Throwable) {
            Timber.w(throwable, "Launching the log window on display $displayId failed")

            false
        }

        if (started) {
            logWindowVisible = true
            // A cached ABSENT from before the launch would make logWindowOnDisplay() answer
            // "hidden" for up to LOG_WINDOW_PROBE_CACHE_MS after a successful show
            lastLogWindowProbe = null
        } else {
            // The launch was refused, but a window from before may still be on the display:
            // force a fresh probe instead of blindly claiming it is gone (or trusting a 5 s
            // cache). The new nonce also stays in validLogWindowNonces in case the activity
            // received it before the refusal was reported.
            logWindowNonce = previousNonce
            lastLogWindowProbe = null
            val probe = detectLogWindow(displayId, force = true)
            logWindowVisible = probe == LogWindowProbe.VISIBLE
        }

        return started
    }

    /**
     * Finishes every task hosted on [displayId].
     *
     * A virtual display's tasks are reparented to the default display when the display goes
     * away; the log window was handled with its finish broadcast, but any third-party app
     * launched on the display used to pop onto the phone's screen at that moment.
     */
    private suspend fun finishTasksOnDisplay(displayId: Int) {
        val listing = runCatching {
            shizukuTerminal.executeNow("sh", "-c", "am stack list 2>/dev/null").output
        }.getOrNull()

        var taskIds = listing?.let { parseTasksOnDisplay(it, displayId) }.orEmpty()

        // Android 11+ and several OEM ROMs print RootTask rows from `am stack list` (or
        // dropped the subcommand); finishing the display's tasks is the only thing that stops
        // third-party apps from being reparented onto the phone's screen, so fall back to
        // `dumpsys activity activities` instead of silently doing nothing.
        if (taskIds.isEmpty()) {
            val dump = runCatching {
                shizukuTerminal.executeNow(
                    "sh",
                    "-c",
                    "dumpsys activity activities 2>/dev/null | grep -E '^[[:space:]]*Display #|Task\\{'",
                ).output
            }.getOrNull()

            if (dump != null) taskIds = parseTasksOnDisplayDump(dump, displayId)
        }

        if (taskIds.isEmpty()) {
            Timber.w("No tasks parsed for display $displayId: ${listing?.take(200)}")
            return
        }

        runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                taskIds.joinToString("; ") { id -> "am task remove $id" } + " >/dev/null 2>&1",
            )
        }.onFailure { Timber.w(it, "Finishing tasks on display $displayId failed") }
    }

    /** Last lines of the host log, so a failure message says why instead of "it did not start". */
    private suspend fun stopHost() {
        // The host polls for this file, so touching it is an orderly shutdown that releases the
        // VirtualDisplay; pkill is the fallback for a host that no longer polls (and for a
        // display left behind by an earlier LogFox process).
        runCatching {
            // Give the host a moment to release the display itself (`VirtualDisplay.release`
            // runs on its main loop) before SIGKILL. Killing it mid-loop makes the system tear
            // the display down abruptly and the log window jumps to the main screen.
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "touch $STOP_PATH; pid=\$(sed -n 's/^pid=//p' $STATE_PATH 2>/dev/null); " +
                    "i=0; while { " +
                    "case \"\$pid\" in " +
                    "''|*[!0-9]*) pgrep -f 'vd[.]VdMai[n] --serve';; " +
                    "*) kill -0 \"\$pid\" 2>/dev/null;; " +
                    "esac; } >/dev/null 2>&1 && " +
                    "[ \$i -lt $STOP_WAIT_CHECKS ]; do sleep 0.1; i=\$((i+1)); done; " +
                    "case \"\$pid\" in ''|*[!0-9]*) ;; *) kill -9 \"\$pid\" 2>/dev/null;; esac; " +
                    // pkill only when no pid was recorded: an unconditional pkill killed a
                    // host that belonged to someone else (manual app_process run, another
                    // install) on every stop of this process
                    "case \"\$pid\" in ''|*[!0-9]*) pkill -f 'vd[.]VdMai[n] --serve' 2>/dev/null;; esac; " +
                    "rm -f $STATE_PATH $STOP_PATH $CAPTURE_PATH $PREVIEW_PATH $LAUNCH_PATH $STREAM_PATH; " +
                    "echo STOPPED",
            )
        }.onFailure { Timber.w(it, "Stopping the virtual display failed") }
    }

    /**
     * Whether the adaptive host failed recently.
     *
     * This used to be a permanent preference flag: a single transient probe failure disabled
     * the adaptive host - and with it the requested display size - until the app's data was
     * cleared. The same logic has a timed cooldown now, like [hostCaptureBlockedUntil].
     */
    private fun isAdaptiveDisabled(): Boolean = runCatching {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        // Old builds stored a permanent flag: drop it so those installs retry as well
        if (preferences.getBoolean(PREF_ADAPTIVE_FAILED, false)) {
            preferences.edit().remove(PREF_ADAPTIVE_FAILED).apply()

            return@runCatching false
        }

        val failedAt = preferences.getLong(PREF_ADAPTIVE_FAILED_AT, 0L)
        val now = SystemClock.elapsedRealtime()

        // A reboot resets elapsedRealtime: a timestamp from before the boot is ignored
        failedAt != 0L && now >= failedAt && now - failedAt < ADAPTIVE_RETRY_MS
    }.getOrDefault(false)

    private fun disableAdaptive(reason: String) {
        Timber.w("Adaptive virtual display host unusable for now, using the legacy host: $reason")

        runCatching {
            PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putLong(PREF_ADAPTIVE_FAILED_AT, SystemClock.elapsedRealtime())
                .remove(PREF_ADAPTIVE_FAILED)
                .apply()
        }
    }

    override suspend fun hostLogTail(): String? = runCatchingCancellable {
        shizukuTerminal.executeNow("sh", "-c", "tail -n 5 $LOG_PATH 2>/dev/null")
            .output
            .trim()
            .takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Display id for an action: the cached one when this process started the host, otherwise
     * the state file. Saves one privileged `cat` per tap/swipe/script step.
     */
    private suspend fun activeDisplayId(): Int? = runningDisplayId()

    /**
     * Whether a [stop] was requested recently enough to cancel a [start] that is only now
     * entering the lifecycle lock.
     *
     * Only the entry of a start uses this. A start that is *already* running is cancelled by
     * [stopRequestedSince]: the timestamp expires after [STOP_REQUEST_TTL_MS], and a start that
     * took longer than that used to see "no stop pending" and launch the display anyway.
     */
    private fun stopRequested(): Boolean {
        val at = pendingStopRequestAt
        val now = SystemClock.elapsedRealtime()

        return at != 0L && now >= at && now - at < STOP_REQUEST_TTL_MS
    }

    /** True when a stop was requested after [generation] was captured. Never expires. */
    private fun stopRequestedSince(generation: Long): Boolean = stopGeneration.get() != generation

    private fun requestStop() {
        // The generation is bumped next to the timestamp: the timestamp is for a start that has
        // not entered the lock yet, the generation is what unwinds a start that is already in it
        stopGeneration.incrementAndGet()
        pendingStopRequestAt = SystemClock.elapsedRealtime()
    }

    private fun clearStopRequest() {
        pendingStopRequestAt = 0L
    }

    private enum class HostProbe { Alive, Gone, Unknown }

    private data class CombinedProbe(val state: StateProbe, val host: HostProbe)

    private sealed interface StateProbe {
        data class Running(val displayId: Int, val size: String?) : StateProbe

        /** The state file is absent or empty: no host started by this or an earlier process. */
        data object None : StateProbe

        /** The privileged query failed; says nothing about whether a display is running. */
        data object Unknown : StateProbe
    }

    /**
     * Reads the state file AND verifies the host process in one privileged shell call.
     *
     * Previously `state()` ran `cat` then `pgrep` as two `sh -c` commands (a TOCTOU window
     * between them), and every status refresh paid two binder round trips. The host now
     * writes `pid=` into [STATE_PATH] (see VdMain.java), so the same command checks that exact
     * pid with `kill -0`; the global `pgrep` remains only as a fallback for a legacy state file
     * without `pid=`. Both markers are matched as whole lines so text in the state file can
     * never be mistaken for a probe marker.
     */
    private suspend fun probeStateAndHost(): CombinedProbe {
        val hostCheck =
            "{ pid=\$(sed -n 's/^pid=//p' $STATE_PATH 2>/dev/null); " +
                "case \"\$pid\" in " +
                "''|*[!0-9]*) pgrep -f 'vd[.]VdMai[n]' >/dev/null 2>&1 && echo VD_PROBE_HOST=ALIVE || echo VD_PROBE_HOST=GONE;; " +
                "*) kill -0 \"\$pid\" 2>/dev/null && echo VD_PROBE_HOST=ALIVE || echo VD_PROBE_HOST=GONE;; " +
                "esac; }"

        val command =
            "{ if [ -s $STATE_PATH ]; then cat $STATE_PATH; else echo VD_STATE_NO_FILE; fi; }; $hostCheck"

        val result = executeNowCatching(
            "sh",
            "-c",
            command,
            what = "Probing the virtual display state failed",
        ) ?: return CombinedProbe(StateProbe.Unknown, HostProbe.Unknown)

        val output = result.output

        if (output.isBlank()) return CombinedProbe(StateProbe.Unknown, HostProbe.Unknown)

        val lines = output.lineSequence().map { it.trim() }.toList()

        val host = when {
            "VD_PROBE_HOST=ALIVE" in lines -> HostProbe.Alive
            "VD_PROBE_HOST=GONE" in lines -> HostProbe.Gone
            else -> HostProbe.Unknown
        }

        val state = if ("VD_STATE_NO_FILE" in lines) {
            StateProbe.None
        } else {
            val displayId = lines
                .firstOrNull { it.startsWith("display=") }
                ?.removePrefix("display=")
                ?.trim()
                ?.toIntOrNull()

            if (displayId == null) {
                StateProbe.None
            } else {
                val size = lines
                    .firstOrNull { it.startsWith("size=") }
                    ?.removePrefix("size=")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }

                StateProbe.Running(displayId, size)
            }
        }

        return CombinedProbe(state, host)
    }

    private suspend fun probeState(): StateProbe = probeStateAndHost().state

    private suspend fun probeHostAlive(): HostProbe = probeStateAndHost().host

    private companion object {
        private val KEY_PATTERN = Regex("[A-Za-z0-9_]+")
        private val COMPONENT_PATTERN = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.\\$]+")
        private val STACK_DISPLAY_REGEX = Regex("displayId=([0-9]+)")
        private val STACK_TASK_REGEX = Regex("taskId=([0-9]+)")

        /**
         * A `Display #N` header of `dumpsys activity activities` / `dumpsys display`.
         *
         * Anchored on the text rather than on the line start: the header is indented differently
         * between Android versions ("Display #0 (activities from top to bottom):", "  Display #5
         * (state=ON, ...)") and a `^\s*` anchor missed the forms that carried a prefix.
         */
        private val DUMPSYS_DISPLAY_REGEX = Regex("Display #([0-9]+)")
        private val DUMPSYS_TASK_REGEX = Regex("Task\\{[^}]*#([0-9]+)")

        /**
         * Task ids belonging to [displayId], parsed from `am stack list`.
         *
         * Lines are grouped by each root task header (`... displayId=N ...`) and the `taskId=N`
         * rows that follow it. Anything that does not parse is ignored: finishing tasks is a
         * best-effort safety step and must never touch a task on another display.
         */
        internal fun parseTasksOnDisplay(listing: String, displayId: Int): List<Long> {
            var currentDisplay = -1
            val ids = ArrayList<Long>()

            for (line in listing.lineSequence()) {
                val displayMatch = STACK_DISPLAY_REGEX.find(line)

                if (displayMatch != null) {
                    currentDisplay = displayMatch.groupValues[1].toIntOrNull() ?: -1
                    continue
                }

                if (currentDisplay != displayId) continue

                val taskMatch = STACK_TASK_REGEX.find(line) ?: continue
                taskMatch.groupValues[1].toLongOrNull()?.let(ids::add)
            }

            return ids.distinct()
        }

        /**
         * Task ids belonging to [displayId], parsed from the compacted
         * `dumpsys activity activities` rows (`Display #N` sections, `Task{... #ID ...}` rows).
         */
        internal fun parseTasksOnDisplayDump(dump: String, displayId: Int): List<Long> {
            var currentDisplay = -1
            val ids = ArrayList<Long>()

            for (line in dump.lineSequence()) {
                val displayMatch = DUMPSYS_DISPLAY_REGEX.find(line)

                if (displayMatch != null) {
                    currentDisplay = displayMatch.groupValues[1].toIntOrNull() ?: -1
                    continue
                }

                if (currentDisplay != displayId) continue

                val taskMatch = DUMPSYS_TASK_REGEX.find(line) ?: continue
                taskMatch.groupValues[1].toLongOrNull()?.let(ids::add)
            }

            return ids.distinct()
        }

        /**
         * Whether the log window activity appears under `Display #N` in the compacted
         * `dumpsys activity activities` rows.
         */
        internal fun parseLogWindowOnDisplay(dump: String, displayId: Int): Boolean =
            parseActivityOnDisplay(dump, displayId, LOGS_ACTIVITY_SIMPLE_NAME)

        /**
         * Three-state form of [parseLogWindowOnDisplay]: a dump that cannot be read at all is
         * [DisplayDumpPresence.UNUSABLE], not "no window on this display".
         */
        internal fun parseLogWindowPresence(dump: String, displayId: Int): DisplayDumpPresence =
            parseActivityPresence(dump, displayId, LOGS_ACTIVITY_SIMPLE_NAME)

        /**
         * Whether a line of [displayId]'s section of the compacted `dumpsys activity activities`
         * rows contains [needle] (an activity class name).
         */
        internal fun parseActivityOnDisplay(dump: String, displayId: Int, needle: String): Boolean =
            parseActivityPresence(dump, displayId, needle) == DisplayDumpPresence.FOUND

        /**
         * Looks [needle] up in the section of [displayId], telling "not there" apart from "could
         * not read the dump".
         *
         * The boolean version answered `false` for both, so a `dumpsys` that came back empty (a
         * Shizuku blip, a truncated reply) was taken for proof that the log window is not on the
         * display - and the caller then either relaunched a window that was already there or
         * reported it as hidden.
         */
        internal fun parseActivityPresence(
            dump: String,
            displayId: Int,
            needle: String,
        ): DisplayDumpPresence {
            var currentDisplay = -1
            var sawDisplayHeader = false

            for (line in dump.lineSequence()) {
                val displayMatch = DUMPSYS_DISPLAY_REGEX.find(line)

                if (displayMatch != null) {
                    currentDisplay = displayMatch.groupValues[1].toIntOrNull() ?: -1
                    sawDisplayHeader = true

                    continue
                }

                if (currentDisplay == displayId && line.contains(needle)) return DisplayDumpPresence.FOUND
            }

            return if (sawDisplayHeader) DisplayDumpPresence.NOT_FOUND else DisplayDumpPresence.UNUSABLE
        }

        const val BASE_PATH = "/data/local/tmp"
        const val LEGACY_JAR_PATH = "$BASE_PATH/vd.jar"

        /** Fixed geometry of the bundled legacy host (it never writes a `size=` line). */
        const val LEGACY_GEOMETRY = "720x1280@320"
        const val ADAPTIVE_JAR_PATH = "$BASE_PATH/vd-adaptive.jar"
        const val STATE_PATH = "$BASE_PATH/vdisplay.state"
        const val STOP_PATH = "$BASE_PATH/vdisplay.stop"
        const val LOG_PATH = "$BASE_PATH/vdisplay.log"
        const val PREVIEW_PATH = "$BASE_PATH/vdisplay-preview.jpg"
        const val CAPTURE_PATH = "$BASE_PATH/vdisplay.capture"
        const val LAUNCH_PATH = "$BASE_PATH/vdisplay.launch"
        const val STREAM_PATH = "$BASE_PATH/vdisplay.stream"
        const val FIFO_PATH = "$BASE_PATH/vdisplay.fifo"

        /** Time a streaming preview waits for its first frame before falling back to polling. */
        const val STREAM_FIRST_FRAME_TIMEOUT_MS = 2_500L

        /**
         * Silence that ends a running stream: the host replays its last frame every 700 ms
         * even when the screen is static, so 5 s without a byte means the stream is dead.
         */
        const val STREAM_IDLE_TIMEOUT_MS = 5_000L
        const val STREAM_WATCHDOG_TICK_MS = 500L
        const val READER_JOIN_TIMEOUT_MS = 250L
        const val MAX_STREAM_FRAME_BYTES = 4 * 1024 * 1024

        /** Width asked from the host for a preview JPEG (the dialog shows 360-720 px wide). */
        const val CAPTURE_WIDTH = 720
        const val MAX_PREVIEW_STREAM_WIDTH = 1080

        /**
         * How long the host gets to answer a capture request: 24 x 50 ms = 1.2 s in the shell
         * loop, and 2 s for the pipe read.
         *
         * Both the host request and the `screencap` fallback run under the same lock, so their
         * budgets add up: the old 6 s + 4 s let one preview request hold the lock for 10 s - a
         * second client (or the MCP preview) waited all of it. 2 s + 2.5 s keeps the worst case
         * under 5 s, which is also the deadline of one `executeNow` call. A host that has no
         * capture protocol (the bundled legacy one) now also gives up after 1.2 s instead of 3 s.
         */
        const val CAPTURE_WAIT_CHECKS = 24
        const val CAPTURE_TIMEOUT_MS = 2_000L

        /**
         * Budget of the `screencap -d` fallback. It has to stay below the 5 s deadline of one
         * Shizuku `executeNow` call: with the old 8 s the client gave up before the stream did,
         * so every slow frame was also reported as a failed privileged call.
         */
        const val SCREENCAP_TIMEOUT_MS = 2_500L

        /**
         * A `screencap` frame is reused for this long: the legacy fallback costs a shell spawn
         * plus a multi-megabyte PNG in /data/local/tmp, which is far more than the poll interval.
         */
        const val SCREENCAP_CACHE_MS = 1_000L
        const val POLL_STEP_MS = 50L

        /** While the host capture just failed (e.g. legacy host) try it again after this. */
        const val HOST_CAPTURE_RETRY_MS = 5_000L

        /** "No display" answers are reused this long to avoid a privileged cat on every poll. */
        const val EMPTY_STATE_CACHE_MS = 2_000L
        const val LOG_WINDOW_PROBE_CACHE_MS = 5_000L

        /**
         * How long a *positive* "the log window is on the display" answer is trusted.
         *
         * A positive answer used to be written into the process-local `logWindowVisible` flag,
         * which nothing ever cleared: a window closed from outside (or killed) stayed "shown" for
         * the rest of the process. It is re-checked like a negative one now, just less often.
         */
        const val LOG_WINDOW_VISIBLE_TTL_MS = 10_000L

        /** How long the launchable-app list is reused before querying the package manager again. */
        const val APPS_CACHE_MS = 10_000L

        /** Real host capture misses in a row before the host is treated as suspect. */
        const val MAX_CAPTURE_FAILURES = 3

        /** 10 x 100 ms: the host exits itself on stop now, the wait is only a short grace. */
        const val STOP_WAIT_CHECKS = 10
        const val ASSET_LEGACY = "vdisplay/vd.jar"
        const val ASSET_ADAPTIVE = "vdisplay/vd-adaptive.jar"

        /** Legacy permanent flag from old builds; only read to migrate it away. */
        const val PREF_ADAPTIVE_FAILED = "pref_vd_adaptive_failed"

        const val PREF_ADAPTIVE_FAILED_AT = "pref_vd_adaptive_failed_at"

        /** How long a failed adaptive host is skipped before it is tried again. */
        const val ADAPTIVE_RETRY_MS = 10 * 60 * 1000L

        const val HEX_DIGITS = "0123456789abcdef"

        /** Geometry accepted from callers (`--size=WxH@DPI`), kept shell-safe. */
        val SIZE_PATTERN = Regex("\\d{2,5}x\\d{2,5}(@\\d{2,4})?")
        const val MIN_SIZE = 240
        const val MAX_SIZE = 4096
        const val MAX_PIXELS = 4096L * 2160L
        const val MIN_DPI = 120
        const val MAX_DPI = 640

        /**
         * The window that is launched onto the display. Declared in the app module's manifest,
         * so the name is stable; this module cannot reference the class directly (it is a
         * higher layer).
         */
        const val LOGS_ACTIVITY = "com.f0x1d.logfox.vdisplay.VirtualDisplayLogsActivity"

        /**
         * How the log window activity appears in `dumpsys activity activities`: the class name
         * alone matches both `pkg/.VirtualDisplayLogsActivity` and the long spelling.
         */
        const val LOGS_ACTIVITY_SIMPLE_NAME = "VirtualDisplayLogsActivity"

        /**
         * 18 x 200 ms (~3.6 s): the wait runs inside one executeNow call whose binder deadline is
         * 5 s. The old 75 checks (15 s) could never finish before the client timed out, so a
         * slow host start always looked like a failure even though the detached host came up
         * moments later.
         */
        const val MAX_STATE_CHECKS = 18

        /** input/am steps are processes of their own: keep each batch well inside the 5 s call. */
        const val MAX_BATCH_STEPS = 4

        /**
         * Estimated cost a batch may reach before it is flushed. A privileged call gives up
         * after 5 s, so the budget leaves room for the shell itself.
         */
        const val MAX_BATCH_MILLIS = 3_500L

        /** Estimated cost of one plain `input` step (process spawn + event injection). */
        const val BATCH_STEP_COST_MS = 300L

        /** `am start` also waits for the activity to come up. */
        const val BATCH_START_COST_MS = 1_500L

        /**
         * Longest pause one `wait` step may insert. The delay runs while [actionMutex] is held,
         * so an unbounded value (a corrupted recording, a hostile script) froze every other
         * input call of the process.
         */
        const val MAX_WAIT_MS = VirtualDisplayUseCase.MAX_WAIT_STEP_MS

        /**
         * Longest total time one [perform] call may spend in `wait` steps. The waits run while
         * [actionMutex] is held, so a script (or a corrupted recording) summing to minutes
         * blocked every other input call of the app for that long. Exceeding it stops the
         * remaining steps and makes the call report a failure.
         *
         * A caller with more waiting than this to do (playback of a recording whose gaps add up
         * to minutes) slices its script into batches that fit, see
         * `PlayVirtualDisplayRecordingUseCaseImpl`.
         */
        const val MAX_SCRIPT_WAIT_MS = 60_000L

        /** Step reasons kept in [VirtualDisplayUseCase.PerformResult]: enough to explain a script. */
        const val MAX_SKIP_REASONS = 3

        /**
         * How long a display id this process knows about is trusted before the host process is
         * checked again. A host that was killed from outside left the cached id behind, and
         * `input -d <id>` exits 0 while injecting into nothing.
         */
        const val KNOWN_DISPLAY_TTL_MS = 15_000L

        /**
         * How long [stop] waits for [lifecycleMutex] before it leaves the teardown to the
         * start() holding it. A start that is deploying/probing the host takes 10-15 s, and the
         * stop used to block for all of it even though the display was about to be released.
         */
        const val STOP_WAIT_MS = 4_000L

        /** Granularity of the bounded wait for [lifecycleMutex] in `stop()`. */
        const val STOP_WAIT_POLL_MS = 50L

        /**
         * How long a `requestStop` stays valid for a start that has not entered the lifecycle
         * lock yet. A stop that never got the lock must not cancel a start that happens minutes
         * later, so the request expires on its own.
         *
         * A start that is *already* running is cancelled by [stopGeneration], which never
         * expires - this timestamp alone was what let a start that took longer than the TTL reach
         * its next stage boundary, find "no stop pending" and launch the display anyway.
         */
        const val STOP_REQUEST_TTL_MS = 10_000L

        /**
         * How long a stop that could not take the lifecycle lock waits for the host to disappear,
         * so [VirtualDisplayUseCase.StopResult.HandedOff] is a confirmed answer and not a guess.
         */
        const val STOP_HANDOFF_CONFIRM_MS = 3_000L

        /** How long `stopLocked` waits for an asynchronous recording finalization. */
        const val RECORDING_FINALIZE_WAIT_MS = 2_000L

        /**
         * A SHA-256 as `sha256sum` prints it. Only such an answer may cancel a host upload: the
         * output of a device without `sha256sum` (`sh: sha256sum: not found`) is not a digest, and
         * reading its first word as one re-uploaded the whole jar on every start.
         */
        val SHA256_HEX_PATTERN = Regex("[0-9a-fA-F]{64}")

        const val START_CANCELLED_MESSAGE = "The start was cancelled by a stop request"

        const val NO_STEPS_REASON = "no steps to run"
        const val NO_DISPLAY_REASON = "the virtual display is not running"
        const val SESSION_LOST_REASON = "the virtual display was stopped or restarted while the steps were running"
        const val WAIT_BUDGET_REASON = "the wait budget of the script ran out, the remaining steps were not run"
        const val STEP_FAILED_REASON = "a step failed"
        const val NO_STEP_RAN_REASON = "no step could be run"

        /** Region markers of an `am start` step inside a batch script (see `toShellCommand`). */
        const val START_BEGIN_MARKER = "VD_START_BEGIN"
        const val START_END_MARKER = "VD_START_END"
        const val START_FALLBACK_MARKER = "VD_START_FALLBACK"
        const val ACTIONS_DONE_OK = "VD_ACTIONS_DONE fail=0"

        /** Echoed by the batch script for every step that failed, counted for `failedSteps`. */
        const val STEP_FAIL_MARKER = "VD_STEP_FAIL"

        /**
         * `input` exits 0 even when it injected nothing, so its output is read as well. Only
         * these markers are looked for outside the `am start` regions: a `text` step may
         * legitimately contain the word "Error:".
         */
        val INPUT_FAILURE_MARKERS = listOf("No display", "Exception")

        /**
         * Upper bound of one swipe's duration. `input swipe` blocks for exactly that long
         * inside the privileged batch, whose deadline is 5 s: an unbounded value (a mistyped
         * script or MCP parameter) made the whole batch time out.
         *
         * It has to fit inside [MAX_BATCH_MILLIS] together with [BATCH_STEP_COST_MS] as well:
         * with the old 5 000 ms a recording with a single 5 s swipe asked the batch for 5.3 s
         * while the batch budget was 3.5 s, so the very batch that carried it timed out and every
         * replay of that recording failed. Both the recording side (which stores the duration)
         * and the playback side (which replays it) go through this one constant.
         */
        const val MAX_SWIPE_MS = 3_000

        /**
         * Extra probes for an adaptive host whose state file was not there yet when [startWith]
         * stopped waiting (~3.6 s). Two short probes keep the recovery inside the 5 s deadline
         * of one privileged call, and let a slow device start instead of disabling the adaptive
         * host for [ADAPTIVE_RETRY_MS].
         */
        const val ADAPTIVE_RECOVERY_CHECKS = 2
        const val ADAPTIVE_RECOVERY_INTERVAL_MS = 200L
        const val ADAPTIVE_RECOVERY_PROBE_MS = 600L

    }
}

/**
 * What a privileged probe of the log window on the display really found.
 *
 * [UNKNOWN] is the whole point: the answer used to be a `Boolean`, so a failed `dumpsys` (a
 * Shizuku blip, a truncated reply, a dump without any `Display #N` header) came back as "the
 * window is not on the display" - and the caller then stored a filter for a window that was
 * there, or told the user the window was hidden.
 */
private suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (throwable: Throwable) {
    Result.failure(throwable)
}

private enum class LogWindowProbe {
    /** The log window activity is in the section of the display. */
    VISIBLE,

    /** The dump could be read and the display has no log window. */
    ABSENT,

    /** The query failed or its output could not be parsed: nothing can be said. */
    UNKNOWN,
}

/** Outcome of looking a needle up in one display's section of a `dumpsys` dump. */
private enum class DisplayDumpPresence {
    FOUND,

    NOT_FOUND,

    /** No `Display #N` header at all: the dump was empty, truncated or not a dump. */
    UNUSABLE,
}
