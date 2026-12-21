package com.f0x1d.logfox.crashselfcheck

import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.databinding.ActivityCrashSelfcheckBinding
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * «Crash self-test»: does the crash pipeline still work?
 *
 * Three things can go wrong silently: the log collector is not running, the crash detector does
 * not recognise a crash shape any more (a parser change), or the crash never reaches the
 * database. This screen separates the last two from the first by writing a *real* crash shape
 * into logcat and then asking [CrashesRepository] whether a row appeared, and it reads the
 * crashes Android itself kept in its dropbox through [DropboxCrashReader] - the ones LogFox
 * missed while it was not collecting.
 *
 * The buttons, and why each exists:
 *
 * - **test crash / ANR log line** - writes the exact lines `AndroidRuntime` / `ActivityManager`
 *   print on a crash (`FATAL EXCEPTION: main` + `Process: pkg, PID: n`, or `ANR in pkg`), which
 *   is what the crash data sources key on. Nothing is thrown, the process stays alive, so the
 *   result can be checked a moment later.
 * - **system dropbox** - read-only dump of what the platform stored, through the selected
 *   terminal (Root / Shizuku / ADB).
 * - **real Java crash** - the honest end-to-end check: an uncaught exception on the main
 *   thread. It closes the app, so it is behind a confirmation dialog.
 *
 * A real ANR is deliberately *not* offered: freezing the main thread for five seconds from
 * inside the app is a coin flip between "ANR dialog" and "the system kills the app for a reason
 * unrelated to the test".
 */
@AndroidEntryPoint
class CrashSelfTestActivity : AppCompatActivity() {

    private companion object {
        const val TAG_RUNTIME = "AndroidRuntime"
        const val TAG_ACTIVITY_MANAGER = "ActivityManager"

        /** Time the collector gets to store the crash the lines describe. */
        const val VERIFY_DELAY_MS = 2_500L
    }

    @Inject
    lateinit var crashesRepository: CrashesRepository

    @Inject
    lateinit var dropboxCrashReader: DropboxCrashReader

    private lateinit var binding: ActivityCrashSelfcheckBinding

    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityCrashSelfcheckBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.crashSelfcheckScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.crashSelfcheckToolbar.setNavigationOnClickListener { finish() }

        binding.crashSelfcheckCrashLine.setOnClickListener { writeTestCrash() }
        binding.crashSelfcheckAnrLine.setOnClickListener { writeTestAnr() }
        binding.crashSelfcheckDropbox.setOnClickListener { readDropbox() }
        binding.crashSelfcheckJava.setOnClickListener { confirmRealCrash() }
    }

    private fun writeTestCrash() {
        val self = packageName

        runTest(
            emit = {
                Log.e(TAG_RUNTIME, "FATAL EXCEPTION: main")
                Log.e(TAG_RUNTIME, "Process: $self, PID: ${Process.myPid()}")
                Log.e(TAG_RUNTIME, "java.lang.RuntimeException: LogFox self-test crash")
                Log.e(
                    TAG_RUNTIME,
                    "\tat com.f0x1d.logfox.crashselfcheck.CrashSelfTestActivity.writeTestCrash" +
                        "(CrashSelfTestActivity.kt:1)",
                )
            },
        )
    }

    private fun writeTestAnr() {
        val self = packageName

        runTest(
            emit = {
                Log.e(TAG_ACTIVITY_MANAGER, "ANR in $self (LogFox self-test)")
                Log.e(TAG_ACTIVITY_MANAGER, "PID: ${Process.myPid()}")
                Log.e(TAG_ACTIVITY_MANAGER, "Reason: LogFox self-test")
            },
        )
    }

    /**
     * Counts the crashes before, writes the lines, waits, counts again. The only signal that
     * proves anything is a higher count: a missing row means the collector is not running, not
     * that the lines were wrong.
     */
    private fun runTest(emit: () -> Unit) {
        if (job?.isActive == true) return

        job = lifecycleScope.launch {
            val before = crashCount()

            emit()

            binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_checking)

            delay(VERIFY_DELAY_MS)

            val after = crashCount()

            val lines = buildString {
                append(getString(Strings.crash_selfcheck_emitted))
                append("\n\n")
                append(getString(Strings.crash_selfcheck_count, before, after))

                if (after > before) {
                    append("\n")
                    append(getString(Strings.crash_selfcheck_stored, after - before))
                } else {
                    append("\n")
                    append(getString(Strings.crash_selfcheck_not_stored))
                }
            }

            binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_emitted)
            binding.crashSelfcheckOutput.text = lines
        }
    }

    private suspend fun crashCount(): Int = runCatching { crashesRepository.getAll().size }.getOrDefault(-1)

    private fun readDropbox() {
        if (job?.isActive == true) return

        binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_dropbox_reading)
        binding.crashSelfcheckOutput.text = ""

        job = lifecycleScope.launch {
            when (val result = dropboxCrashReader.read()) {
                is DropboxReadResult.Failure -> {
                    binding.crashSelfcheckStatus.text =
                        getString(Strings.crash_selfcheck_dropbox_failed, result.message)
                }

                is DropboxReadResult.Success -> {
                    binding.crashSelfcheckStatus.text = if (result.entries.isEmpty()) {
                        getString(Strings.crash_selfcheck_dropbox_empty)
                    } else {
                        getString(Strings.crash_selfcheck_dropbox_found, result.entries.size)
                    }

                    binding.crashSelfcheckOutput.text = buildString {
                        if (result.truncated) {
                            append(getString(Strings.crash_selfcheck_dropbox_truncated)).append("\n\n")
                        }

                        if (result.failures.isNotEmpty()) {
                            append(
                                getString(
                                    Strings.crash_selfcheck_dropbox_failed_tags,
                                    result.failures.joinToString("; "),
                                ),
                            ).append("\n\n")
                        }

                        for (entry in result.entries) {
                            append(entry.kind)
                            append(" · ").append(entry.timestamp)
                            append("\n  ")

                            append(entry.process ?: "?")

                            entry.packageName?.takeIf { it.isNotEmpty() }?.let { packageName ->
                                append(" (").append(packageName).append(")")
                            }

                            if (entry.summary.isNotEmpty()) {
                                append("\n  ").append(entry.summary)
                            }

                            append("\n\n")
                        }
                    }
                }
            }
        }
    }

    private fun confirmRealCrash() {
        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.crash_selfcheck_java_confirm_title)
            .setMessage(Strings.crash_selfcheck_java_confirm_message)
            .setPositiveButton(Strings.crash_selfcheck_java_confirm_ok) { _, _ -> throwSelfTestCrash() }
            .setNegativeButton(Strings.close, null)
            .show()
    }

    /**
     * The real end-to-end check: no try/catch, main thread. The app closes right after, which is
     * the point - the crash it leaves behind is the one the collector has to store.
     */
    private fun throwSelfTestCrash() {
        throw RuntimeException("LogFox self-test crash")
    }
}
