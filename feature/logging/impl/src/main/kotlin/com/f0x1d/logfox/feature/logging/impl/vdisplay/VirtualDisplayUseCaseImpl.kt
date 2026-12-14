package com.f0x1d.logfox.feature.logging.impl.vdisplay

import android.content.Context
import android.preference.PreferenceManager
import android.util.Base64
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayAction
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayFilter
import com.f0x1d.logfox.feature.logging.api.domain.VirtualDisplayUseCase
import com.f0x1d.logfox.feature.terminals.api.base.Terminal
import com.f0x1d.logfox.feature.terminals.api.di.ShizukuTerminal
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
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
) : VirtualDisplayUseCase {

    /** Why the last host start failed, so [start] can say it instead of "it did not start". */
    private var lastHostFailure: String? = null

    /**
     * Whether the running host implements the capture protocol (the adaptive build does, the
     * bundled legacy host does not). Null until the first capture, which decides it.
     */
    @Volatile
    private var hostCanCapture: Boolean? = null

    // Start/stop are user-driven and each spawns/parks a privileged process; a double tap used
    // to run two hosts and leave the first display unknown to the state file
    private val lifecycleMutex = Mutex()

    /**
     * Display id of a host this process started.
     *
     * [runningDisplayId] is polled from `onResume`, and every poll is a privileged `cat` -
     * a binder round trip per resume just to keep a menu label honest. Until something was
     * started, no host can be running, so the shell is skipped entirely.
     */
    @Volatile
    private var knownDisplayId: Int? = null

    override suspend fun isSupported(): Boolean =
        runCatching { shizukuTerminal.isSupported() }.getOrDefault(false)

    override suspend fun runningDisplayId(): Int? = withContext(ioDispatcher) {
        knownDisplayId?.let { return@withContext it }

        readState()?.also { knownDisplayId = it }
    }

    override suspend fun start(
        filter: VirtualDisplayFilter,
        size: String?,
    ): VirtualDisplayUseCase.Result = lifecycleMutex.withLock {
        withContext(ioDispatcher) {
            if (!isSupported()) return@withContext VirtualDisplayUseCase.Result.ShizukuUnavailable

            readState()?.let { existing ->
                if (hostAlive()) return@withContext launchOn(existing, filter)

                // The state file outlives a host that crashed or was killed: adopting it would
                // report a display that does not exist, so every window launch and every
                // capture failed until the app was restarted
                Timber.w("Stale virtual display state for display $existing, restarting the host")
                stopHost()
                knownDisplayId = null
            }

            if (!isAdaptiveDisabled()) {
                // Preferred build: display size/density read from the real main display
                val adaptiveId = startWith(ASSET_ADAPTIVE, ADAPTIVE_JAR_PATH, probe = true, size = size)

                if (adaptiveId != null) {
                    knownDisplayId = adaptiveId

                    return@withContext launchOn(adaptiveId, filter)
                }

                // That build could not start here (old ART, hidden-API enforcement, ...).
                // Remember it so the next start does not pay another timeout, and fall back
                // to the known-good 720x1280 host.
                disableAdaptive(lastHostFailure ?: "no display id")
                stopHost()
            }

            // No probe for the bundled host: it predates `--probe`, and running it with an
            // unknown argument would create a display and then idle for five minutes
            // The bundled host has a fixed geometry: a requested size cannot be honoured
            val legacyId = startWith(ASSET_LEGACY, LEGACY_JAR_PATH, probe = false, size = null)
                ?: return@withContext VirtualDisplayUseCase.Result.Failed(
                    lastHostFailure ?: "the host did not report a display id",
                )

            knownDisplayId = legacyId

            launchOn(legacyId, filter)
        }
    }

    private suspend fun launchOn(
        displayId: Int,
        filter: VirtualDisplayFilter,
    ): VirtualDisplayUseCase.Result {
        if (!showOnDisplay(displayId, filter)) {
            return VirtualDisplayUseCase.Result.Failed(
                "Display $displayId was created but the log window could not be started on it.",
            )
        }

        return VirtualDisplayUseCase.Result.Ready(displayId)
    }

    /** Deploys [asset] to [jarPath], optionally probes it and starts it; null on failure. */
    private suspend fun startWith(
        asset: String,
        jarPath: String,
        probe: Boolean,
        size: String?,
    ): Int? {
        lastHostFailure = null

        deployHost(asset, jarPath)?.let { failure ->
            Timber.w("Deploying $asset failed: $failure")
            lastHostFailure = "deploy failed: $failure"

            return null
        }

        // A jar that cannot even load its main class (Java bytecode instead of dex, a jar the
        // runtime rejects, hidden-API blocked createVirtualDisplay) fails in under a second and
        // used to be indistinguishable from "the display took 15 s to appear". Probe first: it
        // turns a 15 s wait plus a tombstone into one quick, explainable failure.
        if (probe && !probeHost(jarPath)) {
            lastHostFailure = "probe failed: ${hostLogTail() ?: "no host log"}"

            return null
        }

        val displayId = startHost(jarPath, size)

        if (displayId == null) {
            lastHostFailure = "the host did not report a display id: ${hostLogTail() ?: "no host log"}"
        }

        return displayId
    }

    /** Runs the host with `--probe`: validates context + hidden-API access, creates nothing. */
    private suspend fun probeHost(jarPath: String): Boolean = runCatching {
        val result = shizukuTerminal.executeNow(
            "sh",
            "-c",
            "CLASSPATH=$jarPath app_process -Djava.class.path=$jarPath /system/bin vd.VdMain --probe " +
                "2>&1 | tail -n 20",
        )

        val output = result.output

        Timber.d("Host probe for $jarPath: $output")

        output.contains("PROBE_OK")
    }.getOrElse { throwable ->
        Timber.w(throwable, "Probing $jarPath failed")

        false
    }

    override suspend fun updateFilter(filter: VirtualDisplayFilter): Boolean = withContext(ioDispatcher) {
        val displayId = activeDisplayId() ?: return@withContext false

        showOnDisplay(displayId, filter)
    }

    override suspend fun capturePreview(): ByteArray? = withContext(ioDispatcher) {
        // The preview loop runs at 1 fps: a second `cat` of the state file per frame is pure
        // overhead once this process started the host itself
        val displayId = activeDisplayId() ?: return@withContext null

        // The host already receives every frame of its own display: asking it to encode one
        // PNG is exact (it is this display's content, not whatever SurfaceFlinger maps to the
        // id) and needs no sed gymnastics. The shell also waits for the file, so the whole
        // capture is a single privileged call.
        // Probed once: the legacy host has no capture support, and waiting for a file it will
        // never write costs the full timeout on every frame of the preview loop
        val hostCapture = hostCanCapture

        val fromHost = if (hostCapture == false) {
            null
        } else {
            runCatching {
                shizukuTerminal.executeNow(
                    "sh",
                    "-c",
                    "rm -f $PREVIEW_PATH; touch $CAPTURE_PATH; " +
                        "i=0; while [ \$i -lt $CAPTURE_CHECKS ]; do [ -s $PREVIEW_PATH ] && break; " +
                        "sleep 0.2; i=\$((i+1)); done; base64 $PREVIEW_PATH 2>/dev/null",
                )
            }.getOrNull()?.output?.trim()?.takeIf { it.isNotEmpty() }
                .also { result -> if (result == null) hostCanCapture = false }
        }

        if (fromHost != null) hostCanCapture = true

        val encoded = fromHost
            ?: runCatching {
                // Fallback for the legacy host, which does not implement the capture file.
                // The old file is removed first: encoding a stale frame from a previous
                // session as "the current screen" is worse than reporting a failure.
                shizukuTerminal.executeNow(
                    "sh",
                    "-c",
                    "rm -f $PREVIEW_PATH; screencap -d $displayId -p $PREVIEW_PATH 2>/dev/null; " +
                        "base64 $PREVIEW_PATH 2>/dev/null",
                )
            }.getOrNull()?.output?.trim()

        if (encoded.isNullOrEmpty()) return@withContext null

        runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
    }

    override suspend fun tap(x: Int, y: Int): Boolean = withContext(ioDispatcher) {
        val displayId = activeDisplayId() ?: return@withContext false

        runCatching {
            shizukuTerminal.executeNow("sh", "-c", "input -d $displayId tap $x $y")
        }.onFailure { Timber.w(it, "Tapping display $displayId failed") }.isSuccess
    }

    override suspend fun swipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Int,
    ): Boolean = withContext(ioDispatcher) {
        val displayId = activeDisplayId() ?: return@withContext false

        runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "input -d $displayId swipe $fromX $fromY $toX $toY $durationMs",
            )
        }.onFailure { Timber.w(it, "Swiping display $displayId failed") }.isSuccess
    }

    override suspend fun perform(actions: List<VirtualDisplayAction>): Boolean = withContext(ioDispatcher) {
        if (actions.isEmpty()) return@withContext false

        val displayId = activeDisplayId() ?: return@withContext false

        // One shell invocation for the whole script: twenty steps used to be twenty binder
        // round trips plus twenty process spawns, which made "drive the display" feel slow.
        // Each line is validated before it is embedded, so a script coming from an MCP client
        // cannot break out of the command it is placed in.
        val script = buildString {
            append("D=").append(displayId).append('\n')

            actions.forEach { action ->
                action.toShellCommand()?.let { line -> append(line).append('\n') }
            }

            append("echo VD_ACTIONS_DONE")
        }

        runCatching {
            shizukuTerminal.executeNow("sh", "-c", script).output.contains("VD_ACTIONS_DONE")
        }.onFailure { Timber.w(it, "Running ${actions.size} display action(s) failed") }
            .getOrDefault(false)
    }

    private fun VirtualDisplayAction.toShellCommand(): String? = when (this) {
        is VirtualDisplayAction.Tap -> "input -d \$D tap $x $y"

        is VirtualDisplayAction.Swipe ->
            "input -d \$D swipe $fromX $fromY $toX $toY ${durationMs.coerceAtLeast(1)}"

        is VirtualDisplayAction.Key -> {
            // Only a plain key name/code: `input` takes one token here, and anything else
            // would be a second command
            if (key.matches(Regex("[A-Za-z0-9_]+"))) "input -d \$D keyevent $key" else null
        }

        is VirtualDisplayAction.Text -> {
            // `input` handles single quotes, so the usual `'\''` dance is enough
            val escaped = text.replace("'", "'\\''")

            when {
                escaped.isEmpty() -> null

                // `input text` only accepts printable ASCII
                text.all { character -> character.code in 0x20..0x7E } ->
                    "input -d \$D text '$escaped'"

                else -> {
                    // Non-ASCII goes through the clipboard and a paste key (the two spellings
                    // of the shell command cover Android 12+ and vendor builds); if neither
                    // exists the paste fails and the ASCII attempt is the last resort
                    "(cmd clipboard set-text '$escaped' >/dev/null 2>&1 || " +
                        "cmd clipboard set-primary-clip '$escaped' >/dev/null 2>&1) && " +
                        "input -d \$D keyevent 279 || input -d \$D text '$escaped'"
                }
            }
        }

        is VirtualDisplayAction.Start -> {
            if (component.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.\\\$]+"))) {
                "am start --display \$D -n $component > /dev/null 2>&1"
            } else {
                null
            }
        }

        is VirtualDisplayAction.Wait -> "sleep " + (millis.coerceIn(0L, 60_000L) / 1000.0)
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        withContext(ioDispatcher) {
            knownDisplayId = null

            // Stopping must work even when Shizuku went away: touching the stop file is the
            // only way to release a display whose host is still alive, and the state file has
            // to be cleared either way so the next start does not adopt a ghost display.
            runCatching { stopHost() }

            Unit
        }
    }

    private suspend fun deployHost(asset: String, jarPath: String): String? {
        val bytes = assetBytes(asset)

        val existing = runCatching {
            shizukuTerminal.executeNow("sh", "-c", "wc -c < $jarPath 2>/dev/null")
                .output.trim()
                .toIntOrNull()
        }.getOrNull()

        if (existing == bytes.size) return null

        // One argument through `echo`: the Shizuku user service splits its argument string on a
        // unit separator, so raw binary would not survive the transport
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)

        val result = runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "echo '$encoded' | base64 -d > $jarPath && chmod 644 $jarPath && wc -c < $jarPath",
            )
        }.getOrElse { throwable ->
            Timber.w(throwable, "Deploying $asset failed")

            return throwable.localizedMessage ?: "Could not write the virtual display host"
        }

        return if (result.output.trim().toIntOrNull() == bytes.size) {
            null
        } else {
            "Could not write $jarPath (${result.errorOutput.take(200)})"
        }
    }

    private fun assetBytes(asset: String): ByteArray = context.assets.open(asset).use { input ->
        ByteArrayOutputStream(32 * 1024).also { output -> input.copyTo(output) }.toByteArray()
    }

    private suspend fun startHost(jarPath: String, size: String?): Int? {
        // Both spellings of the class path are set on purpose: the environment variable is what
        // the original host relied on, while `-Djava.class.path` is the documented app_process
        // option. A runtime that ignores one honours the other, and a host that cannot find
        // vd.VdMain aborts inside ART instead of reporting an error we could read.
        val started = runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "rm -f $STATE_PATH $LOG_PATH $STOP_PATH; " +
                    "CLASSPATH=$jarPath setsid app_process -Djava.class.path=$jarPath " +
                    "/system/bin vd.VdMain --serve" + (size?.let { " --size=$it" } ?: "") + " " +
                    "> $LOG_PATH 2>&1 < /dev/null & echo STARTED",
            )
        }.getOrNull()

        if (started == null || !started.output.contains("STARTED")) {
            Timber.w("Virtual display host did not start: ${started?.errorOutput}")

            return null
        }

        // Wait inside the shell: one privileged call instead of a binder round trip every
        // 250 ms (up to 60 of them), and the wait happens in the shell process rather than in
        // a coroutine that has to wake up repeatedly
        val waited = runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "i=0; while [ \$i -lt $MAX_STATE_CHECKS ]; do " +
                    "if [ -s $STATE_PATH ]; then break; fi; " +
                    "if ! pgrep -f 'vd[.]VdMai[n]' > /dev/null 2>&1; then echo HOST_GONE; break; fi; " +
                    "sleep 0.2; i=\$((i+1)); done; cat $STATE_PATH 2>/dev/null",
            )
        }.getOrNull()

        val displayId = waited
            ?.output
            ?.lineSequence()
            ?.firstOrNull { it.startsWith("display=") }
            ?.removePrefix("display=")
            ?.trim()
            ?.toIntOrNull()

        return displayId
    }

    private suspend fun showOnDisplay(displayId: Int, filter: VirtualDisplayFilter): Boolean = runCatching {
        val command = mutableListOf(
            "am",
            "start",
            "--display",
            displayId.toString(),
            "-n",
            "${context.packageName}/$LOGS_ACTIVITY",
        )

        if (filter.levels.isNotEmpty()) {
            // Sorted so two identical filters always produce the same command
            command.addAll(listOf("--es", VirtualDisplayFilter.EXTRA_LEVELS, filter.levels.sorted().joinToString(",")))
        }

        filter.query?.takeIf { it.isNotEmpty() }?.let { query ->
            command.addAll(listOf("--es", VirtualDisplayFilter.EXTRA_QUERY, query))
        }

        command.addAll(listOf("--ez", VirtualDisplayFilter.EXTRA_CASE_SENSITIVE, filter.caseSensitive.toString()))

        shizukuTerminal.executeNow(*command.toTypedArray()).isSuccessful
    }.getOrElse { throwable ->
        Timber.w(throwable, "Launching the log window on display $displayId failed")

        false
    }

    /** Last lines of the host log, so a failure message says why instead of "it did not start". */
    private suspend fun stopHost() {
        // The host polls for this file, so touching it is an orderly shutdown that releases the
        // VirtualDisplay; pkill is the fallback for a host that no longer polls (and for a
        // display left behind by an earlier LogFox process).
        runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "touch $STOP_PATH; pkill -f 'vd[.]VdMai[n]'; rm -f $STATE_PATH $STOP_PATH; echo STOPPED",
            )
        }.onFailure { Timber.w(it, "Stopping the virtual display failed") }
    }

    private fun isAdaptiveDisabled(): Boolean = runCatching {
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_ADAPTIVE_FAILED, false)
    }.getOrDefault(false)

    private fun disableAdaptive(reason: String) {
        Timber.w("Adaptive virtual display host unusable, using the legacy host: $reason")

        runCatching {
            PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putBoolean(PREF_ADAPTIVE_FAILED, true)
                .apply()
        }
    }

    override suspend fun hostLogTail(): String? = runCatching {
        shizukuTerminal.executeNow("sh", "-c", "tail -n 5 $LOG_PATH 2>/dev/null")
            .output
            .trim()
            .takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Display id for an action: the cached one when this process started the host, otherwise
     * the state file. Saves one privileged `cat` per tap/swipe/script step.
     */
    private suspend fun activeDisplayId(): Int? = knownDisplayId ?: readState()?.also { knownDisplayId = it }

    /** True when the host process from the state file is still running. */
    private suspend fun hostAlive(): Boolean = runCatching {
        shizukuTerminal.executeNow(
            "sh",
            "-c",
            "pgrep -f 'vd[.]VdMai[n]' > /dev/null 2>&1 && echo ALIVE || echo GONE",
        ).output.contains("ALIVE")
    }.getOrDefault(true)

    /** Display id of the running host, or null when the state file is missing/empty. */
    private suspend fun readState(): Int? = runCatching {
        shizukuTerminal.executeNow("sh", "-c", "cat $STATE_PATH 2>/dev/null")
            .output
            .lineSequence()
            .firstOrNull { it.startsWith("display=") }
            ?.removePrefix("display=")
            ?.trim()
            ?.toIntOrNull()
    }.getOrNull()

    private companion object {
        const val BASE_PATH = "/data/local/tmp"
        const val LEGACY_JAR_PATH = "$BASE_PATH/vd.jar"
        const val ADAPTIVE_JAR_PATH = "$BASE_PATH/vd-adaptive.jar"
        const val STATE_PATH = "$BASE_PATH/vdisplay.state"
        const val STOP_PATH = "$BASE_PATH/vdisplay.stop"
        const val LOG_PATH = "$BASE_PATH/vdisplay.log"
        const val PREVIEW_PATH = "$BASE_PATH/vdisplay-preview.png"
        const val CAPTURE_PATH = "$BASE_PATH/vdisplay.capture"
        const val ASSET_LEGACY = "vdisplay/vd.jar"
        const val ASSET_ADAPTIVE = "vdisplay/vd-adaptive.jar"

        /** Set after the adaptive host failed once, so later starts go straight to the legacy one. */
        const val PREF_ADAPTIVE_FAILED = "pref_vd_adaptive_failed"

        /**
         * The window that is launched onto the display. Declared in the app module's manifest,
         * so the name is stable; this module cannot reference the class directly (it is a
         * higher layer).
         */
        const val LOGS_ACTIVITY = "com.f0x1d.logfox.vdisplay.VirtualDisplayLogsActivity"

        /** 75 x 200 ms - the same 15 s budget the polling loop had, spent inside the shell. */
        const val MAX_STATE_CHECKS = 75

        /** 15 x 200 ms: a frame arrives within a second, the rest is slack for a busy device. */
        const val CAPTURE_CHECKS = 15
    }
}
