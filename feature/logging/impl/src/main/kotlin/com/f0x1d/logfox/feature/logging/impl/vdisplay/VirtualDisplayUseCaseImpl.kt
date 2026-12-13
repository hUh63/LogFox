package com.f0x1d.logfox.feature.logging.impl.vdisplay

import android.content.Context
import android.preference.PreferenceManager
import android.util.Base64
import com.f0x1d.logfox.core.di.IODispatcher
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

    // Start/stop are user-driven and each spawns/parks a privileged process; a double tap used
    // to run two hosts and leave the first display unknown to the state file
    private val lifecycleMutex = Mutex()

    override suspend fun isSupported(): Boolean =
        runCatching { shizukuTerminal.isSupported() }.getOrDefault(false)

    override suspend fun runningDisplayId(): Int? = withContext(ioDispatcher) {
        readState()
    }

    override suspend fun start(
        filter: VirtualDisplayFilter,
    ): VirtualDisplayUseCase.Result = lifecycleMutex.withLock {
        withContext(ioDispatcher) {
            if (!isSupported()) return@withContext VirtualDisplayUseCase.Result.ShizukuUnavailable

            readState()?.let { existing ->
                return@withContext launchOn(existing, filter)
            }

            if (!isAdaptiveDisabled()) {
                // Preferred build: display size/density read from the real main display
                val adaptiveId = startWith(ASSET_ADAPTIVE, ADAPTIVE_JAR_PATH)

                if (adaptiveId != null) {
                    return@withContext launchOn(adaptiveId, filter)
                }

                // That build could not start here (old ART, hidden-API enforcement, ...).
                // Remember it so the next start does not pay another 15 s timeout, and fall
                // back to the known-good 720x1280 host.
                disableAdaptive("no display id (${hostLogTail()})")
                stopHost()
            }

            val legacyId = startWith(ASSET_LEGACY, LEGACY_JAR_PATH)
                ?: return@withContext VirtualDisplayUseCase.Result.Failed(
                    "the host did not report a display id (${hostLogTail()})",
                )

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

    /** Deploys [asset] to [jarPath] and starts it, or null when it did not come up. */
    private suspend fun startWith(asset: String, jarPath: String): Int? {
        deployHost(asset, jarPath)?.let { failure ->
            Timber.w("Deploying $asset failed: $failure")

            return null
        }

        return startHost(jarPath)
    }

    override suspend fun capturePreview(): ByteArray? = withContext(ioDispatcher) {
        val displayId = readState() ?: return@withContext null

        // `screencap -d` wants the display id, but some builds only expose the SurfaceFlinger
        // id for virtual displays, so the shell tries both. The image comes back base64-encoded:
        // the privileged channel transports text, not binary.
        val result = runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "screencap -d $displayId -p $PREVIEW_PATH 2>/dev/null || " +
                    "{ SF=\$(dumpsys SurfaceFlinger --display-id 2>/dev/null | " +
                    "sed -n 's/^Display \\([0-9]*\\) (Virtual display): displayName=\"minivd\".*/\\1/p' | tail -1); " +
                    "[ -n \"\$SF\" ] && screencap -d \$SF -p $PREVIEW_PATH; }; " +
                    "base64 $PREVIEW_PATH 2>/dev/null",
            )
        }.getOrNull()

        val encoded = result?.output?.trim()

        if (encoded.isNullOrEmpty()) return@withContext null

        runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
    }

    override suspend fun tap(x: Int, y: Int): Boolean = withContext(ioDispatcher) {
        val displayId = readState() ?: return@withContext false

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
        val displayId = readState() ?: return@withContext false

        runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "input -d $displayId swipe $fromX $fromY $toX $toY $durationMs",
            )
        }.onFailure { Timber.w(it, "Swiping display $displayId failed") }.isSuccess
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        withContext(ioDispatcher) {
        if (!isSupported()) return@withContext

        stopHost()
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

    private suspend fun startHost(jarPath: String): Int? {
        val started = runCatching {
            shizukuTerminal.executeNow(
                "sh",
                "-c",
                "rm -f $STATE_PATH $LOG_PATH $STOP_PATH; " +
                    "CLASSPATH=$jarPath setsid app_process /system/bin vd.VdMain --serve " +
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
                "i=0; while [ \$i -lt $MAX_STATE_CHECKS ]; do [ -s $STATE_PATH ] && break; " +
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

    private suspend fun hostLogTail(): String = runCatching {
        shizukuTerminal.executeNow("sh", "-c", "tail -n 5 $LOG_PATH 2>/dev/null")
            .output
            .trim()
            .takeIf { it.isNotEmpty() }
    }.getOrNull() ?: "no host log"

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
    }
}
