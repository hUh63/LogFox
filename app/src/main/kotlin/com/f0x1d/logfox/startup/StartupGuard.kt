package com.f0x1d.logfox.startup

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a broken initialization step from turning "tap the icon" into "the app closes".
 *
 * Two problems are solved here:
 *
 *  1. Every step of [Application.onCreate] runs through [step]. A failure is recorded and
 *     skipped instead of propagating - the process survives even when a single dependency
 *     cannot be created (a linker error from a missing class, a broken preferences value,
 *     a notification channel the OEM refused, ...).
 *  2. Uncaught exceptions are written to `filesDir/crashes/startup_crash_*.txt` BEFORE the
 *     process dies. Those files are converted into regular crash rows on the next start
 *     (see `MainActivity.importStartupCrashes`), so a launch-time crash is visible and
 *     exportable from the crashes screen instead of leaving no trace at all.
 *
 * After a crash the next start enters *safe mode*: non-essential initialisation is skipped so
 * the user can actually get into the app, see what failed and reset it.
 */
object StartupGuard {

    private const val TAG = "StartupGuard"

    private const val PREFS_NAME = "startup_guard"
    private const val KEY_CONSECUTIVE_CRASHES = "consecutive_crashes"
    private const val KEY_LAST_STAGE = "last_stage"
    private const val KEY_LAST_FAILURE = "last_failure"

    private const val SLOW_STEP_MS = 100L
    private const val CRASH_DIR = "crashes"
    private const val STARTUP_CRASH_PREFIX = "startup_crash_"

    private var prefs: SharedPreferences? = null

    @Volatile
    private var applicationContext: Context? = null

    @Volatile
    private var currentStage: String = STAGE_APP

    @Volatile
    private var crashHandlerInstalled: Boolean = false

    /** True when the previous launch did not reach the main screen. */
    @Volatile
    var isSafeMode: Boolean = false
        private set

    /**
     * Set by [markLaunched]. Before this point every uncaught exception is a failed launch;
     * afterwards it is an ordinary runtime crash that the crashes module records itself. The
     * handler used to count those too, so any mid-session crash made the *next* start enter
     * safe mode and import a bogus "startup crash" row.
     */
    @Volatile
    private var startupFinished: Boolean = false

    /** Human readable description of the last failed stage, for the UI. */
    @Volatile
    var lastFailure: String? = null
        private set

    const val STAGE_APP = "application"

    /**
     * Installs the uncaught exception handler as early as possible. It has to be in place
     * before Hilt's generated `onCreate` runs the field injection, because a failure there is
     * one of the ways the process dies before the first frame - and without this nothing at
     * all would be written down.
     */
    fun installCrashHandler(context: Context) {
        applicationContext = context.applicationContext ?: context

        if (crashHandlerInstalled) return
        crashHandlerInstalled = true

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Never let the report itself take the process down differently than the original
            runCatching { recordCrash(thread, error) }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            }
        }
    }

    fun install(application: Application) {
        installCrashHandler(application)

        val context = applicationContext ?: application
        val stored = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        prefs = stored
        pruneExternalReports()

        val consecutive = runCatching {
            stored?.getInt(KEY_CONSECUTIVE_CRASHES, 0) ?: 0
        }.getOrDefault(0)

        // Any crash that happens before markLaunched() counts as a failed launch, so the very
        // next start already runs in safe mode. This is deliberate: after several versions that
        // could not be opened, being able to open the app matters more than every feature.
        isSafeMode = consecutive > 0
        lastFailure = runCatching { stored?.getString(KEY_LAST_FAILURE, null) }.getOrNull()

        stage(STAGE_APP)
    }

    fun stage(name: String) {
        currentStage = name
        runCatching { prefs?.edit()?.putString(KEY_LAST_STAGE, name)?.apply() }
    }

    /**
     * Runs [block] and swallows anything it throws, including [LinkageError]s that R8 or a
     * broken library can produce at class-load time. Those are exactly the failures that used
     * to kill the process before the first frame.
     */
    fun <T> step(name: String, block: () -> T): T? {
        stage(name)

        // A slow step is the difference between "the app starts" and "the logs screen sits
        // empty for seconds": those milliseconds were never written down, so a slow backend
        // bind or a slow database open could only be guessed at.
        val startedAt = System.nanoTime()

        return try {
            block().also { measure(name, startedAt) }
        } catch (t: Throwable) {
            val message = "$name: ${t.javaClass.simpleName}: ${t.message}"
            lastFailure = message
            runCatching { prefs?.edit()?.putString(KEY_LAST_FAILURE, message)?.apply() }
            runCatching { Log.e(TAG, "startup step '$name' failed", t) }

            // A missing class cannot be worked around by the next steps either: switch the rest
            // of this launch to safe mode.
            if (t is LinkageError) isSafeMode = true
            null
        }
    }

    /** Logs a step that took long enough to be felt, so a startup stall is measurable. */
    private fun measure(name: String, startedAt: Long) {
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        if (elapsedMs >= SLOW_STEP_MS) {
            runCatching { Log.w(TAG, "startup step '$name' took ${elapsedMs}ms") }
        }
    }

    /** Called once the main screen is really up. Clears the failed-launch counter. */
    fun markLaunched() {
        startupFinished = true
        isSafeMode = false
        runCatching {
            prefs?.edit()?.putInt(KEY_CONSECUTIVE_CRASHES, 0)?.apply()
        }
    }

    /** Startup crash files that still have to be turned into crash rows. */
    fun pendingStartupCrashes(): List<File> {
        val context = applicationContext ?: return emptyList()
        val dir = File(context.filesDir, CRASH_DIR)
        val files = runCatching {
            dir.listFiles { file ->
                file.isFile && file.name.startsWith(STARTUP_CRASH_PREFIX) && file.name.endsWith(".txt")
            }
        }.getOrNull() ?: return emptyList()

        return files.sortedBy { it.lastModified() }
    }

    /**
     * Deletes one pending startup report and its external convenience copy.
     *
     * Never pass an imported crash's persistent `-crash.log` here: this method only deletes
     * pending `startup_crash_*.txt` reports (see `MainActivity.importStartupCrash`).
     */
    fun deletePending(file: File) {
        if (!file.name.startsWith(STARTUP_CRASH_PREFIX) || !file.name.endsWith(".txt")) return

        runCatching { file.delete() }

        // The external convenience copy (see recordCrash) is no longer needed once the report
        // has become a crash row: before this it stayed on disk forever
        runCatching {
            val context = applicationContext ?: return@runCatching
            File(context.getExternalFilesDir("startup") ?: return@runCatching, file.name).delete()
        }
    }

    /** Removes external copies whose internal twin is already gone (older versions leaked them). */
    private fun pruneExternalReports() {
        runCatching {
            val context = applicationContext ?: return@runCatching
            val externalDir = context.getExternalFilesDir("startup") ?: return@runCatching
            val internalDir = File(context.filesDir, CRASH_DIR)
            externalDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(STARTUP_CRASH_PREFIX) }
                ?.forEach { external -> if (!File(internalDir, external.name).exists()) external.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun recordCrash(thread: Thread, error: Throwable) {
        val context = applicationContext ?: return

        // A crash after the app has fully started is an ordinary crash: the crashes module
        // records it itself. Counting it here used to turn every mid-session crash into safe
        // mode on the next launch plus a fake "startup crash" row.
        if (startupFinished) {
            runCatching { Log.e(TAG, "uncaught exception after startup on ${thread.name}", error) }
            return
        }

        // prefs is assigned in install(), which runs after Hilt's field injection: a crash during
        // injection used to see it null, wrote no counter and safe mode never activated
        val stored = prefs ?: runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()?.also { prefs = it }
        val stage = currentStage
        val time = System.currentTimeMillis()

        val consecutive = runCatching {
            (stored?.getInt(KEY_CONSECUTIVE_CRASHES, 0) ?: 0) + 1
        }.getOrDefault(1)

        runCatching {
            stored?.edit()
                ?.putInt(KEY_CONSECUTIVE_CRASHES, consecutive)
                ?.putString(KEY_LAST_STAGE, stage)
                ?.putString(KEY_LAST_FAILURE, "${error.javaClass.simpleName}: ${error.message}")
                ?.apply()
        }

        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()

        val report = buildString {
            appendLine("startup crash")
            appendLine("time: ${formatTime(time)}")
            appendLine("stage: $stage")
            appendLine("thread: ${thread.name}")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("app: ${versionName ?: "unknown"}")
            appendLine("consecutive failed launches: $consecutive")
            appendLine()
            appendLine(error.stackTraceToString())
        }

        val dir = File(context.filesDir, CRASH_DIR)
        runCatching { if (!dir.exists()) dir.mkdirs() }

        val file = File(dir, "$STARTUP_CRASH_PREFIX$time.txt")
        runCatching { file.writeText(report) }
            .onFailure { Log.e(TAG, "failed to write startup crash report", it) }

        // A copy outside the private directory: when the app cannot be opened at all, the user
        // can still reach this file with a file manager or `adb pull`. That is exactly the case
        // this report exists for.
        runCatching {
            val externalDir = context.getExternalFilesDir("startup") ?: return@runCatching
            if (!externalDir.exists()) externalDir.mkdirs()
            File(externalDir, "$STARTUP_CRASH_PREFIX$time.txt").writeText(report)
        }.onFailure { Log.e(TAG, "failed to write the external startup crash report", it) }
    }

    private fun formatTime(time: Long): String = runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))
    }.getOrDefault(time.toString())
}
