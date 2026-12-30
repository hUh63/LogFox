package com.f0x1d.logfox.crashselfcheck

import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.databinding.ActivityCrashSelfcheckBinding
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.model.DropboxSyncFailureReason
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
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
 * - **import the system dropbox crashes** - the same read, followed by writing the entries into
 *   the crash list through [DropboxCrashImporter] (the same pipeline, notification included).
 *   Without a privileged terminal the read fails with a permission error, which is shown
 *   together with the hint to pick Root / Shizuku / ADB.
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
        const val TAG = "CrashSelfTest"
        const val TAG_RUNTIME = "AndroidRuntime"
        const val TAG_ACTIVITY_MANAGER = "ActivityManager"

        /** Time the collector gets to store the crash the lines describe. */
        const val VERIFY_DELAY_MS = 2_500L

        /** Same gap the layout uses between its buttons. */
        const val BUTTON_TOP_MARGIN_DP = 12
    }

    @Inject
    lateinit var crashesRepository: CrashesRepository

    @Inject
    lateinit var dropboxCrashReader: DropboxCrashReader

    @Inject
    lateinit var dropboxCrashImporter: DropboxCrashImporter

    @Inject
    lateinit var dropboxCrashEditor: DropboxCrashEditor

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

        binding.crashSelfcheckToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.crashSelfcheckCrashLine.setOnClickListener { writeTestCrash() }
        binding.crashSelfcheckAnrLine.setOnClickListener { writeTestAnr() }
        binding.crashSelfcheckDropbox.setOnClickListener { readDropbox() }
        binding.crashSelfcheckJava.setOnClickListener { confirmRealCrash() }

        addDropboxImportButton()
        addDropboxEditButton()
    }

    /**
     * The import button is created here instead of in `activity_crash_selfcheck.xml`: that
     * layout is an app-module resource shared with nothing else, and inserting the view into
     * the existing column keeps the change inside this screen. Styled like its neighbours
     * (outlined) and placed right under the read-only dropbox button, so the two read "look at
     * the dropbox" then "write it into the crash list".
     */
    private fun addDropboxImportButton() {
        val container = binding.crashSelfcheckContent
        val reference = binding.crashSelfcheckDropbox

        val button = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = getString(Strings.crash_selfcheck_dropbox_import)
            setOnClickListener { importDropbox() }
        }

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = (BUTTON_TOP_MARGIN_DP * resources.displayMetrics.density).toInt()
        }

        val index = container.indexOfChild(reference).let { if (it >= 0) it + 1 else container.childCount }

        container.addView(button, index, params)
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
                is DropboxReadResult.Failure -> showDropboxFailure(result.message)

                is DropboxReadResult.Success -> showDropboxEntries(result)
            }
        }
    }

    /**
     * Reads the dropbox and writes what it found into the crash list.
     *
     * The read is the same one the read-only button does; on top of it
     * [DropboxCrashImporter] stores every entry through the normal crash pipeline, so the
     * crashes appear in the crash list and - if crash notifications are on - notify like a
     * crash that was just detected. Entries that are already stored are counted as duplicates,
     * so pressing the button twice adds nothing the second time.
     *
     * A failed read (no terminal permission is the usual reason) collapses the whole run:
     * nothing is written, and the message is shown with the hint to pick a privileged terminal.
     */
    private fun importDropbox() {
        if (job?.isActive == true) return

        binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_dropbox_reading)
        binding.crashSelfcheckOutput.text = ""

        job = lifecycleScope.launch {
            when (val read = dropboxCrashReader.read()) {
                is DropboxReadResult.Failure -> showDropboxFailure(read.message)

                is DropboxReadResult.Success -> {
                    showDropboxEntries(read)

                    if (read.entries.isEmpty()) return@launch

                    binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_dropbox_importing)

                    val summary = try {
                        dropboxCrashImporter.importEntries(read)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (throwable: Throwable) {
                        // The screen reports, it never crashes: an import that fails as a whole
                        // is shown like any other failure
                        Log.w(TAG, "Dropbox import failed", throwable)

                        binding.crashSelfcheckStatus.text = getString(
                            Strings.crash_selfcheck_dropbox_failed,
                            throwable.message ?: throwable.javaClass.simpleName,
                        )

                        return@launch
                    }

                    val summaryText = getString(
                        Strings.crash_selfcheck_dropbox_import_summary,
                        summary.stored,
                        summary.found,
                        summary.duplicates,
                        summary.skipped,
                        summary.failed,
                    )

                    binding.crashSelfcheckStatus.text = summaryText
                    binding.crashSelfcheckOutput.append("\n" + summaryText)
                }
            }
        }
    }

    /** The read as a whole failed: nothing to list, and possibly a hint on how to fix it. */
    private fun showDropboxFailure(message: String) {
        val needsTerminal =
            DropboxCrashMapper.failureReason(message) == DropboxSyncFailureReason.NO_PERMISSION

        binding.crashSelfcheckStatus.text = buildString {
            append(getString(Strings.crash_selfcheck_dropbox_failed, message))

            if (needsTerminal) {
                append("\n\n")
                append(getString(Strings.crash_selfcheck_dropbox_no_permission))
            }
        }
    }

    private fun showDropboxEntries(result: DropboxReadResult.Success) {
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

    /** Button for the dropbox editor (create / modify / delete / restore), root only. */
    private fun addDropboxEditButton() {
        val container = binding.crashSelfcheckContent
        val reference = binding.crashSelfcheckDropbox

        val button = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = getString(Strings.crash_selfcheck_dropbox_edit)
            setOnClickListener { pickDropboxFile() }
        }

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = (BUTTON_TOP_MARGIN_DP * resources.displayMetrics.density).toInt()
        }

        val index = container.indexOfChild(reference).let { if (it >= 0) it + 1 else container.childCount }

        container.addView(button, index, params)
    }

    /**
     * Listing the system dropbox and editing an entry needs root (a shell cannot write under
     * /data/system). The check runs before anything is shown, so a non-root terminal answers
     * with one readable message instead of a failed `sh` line.
     */
    private fun pickDropboxFile() {
        if (job?.isActive == true) return

        job = lifecycleScope.launch {
            binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_dropbox_reading)

            if (!dropboxCrashEditor.isRoot()) {
                binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_dropbox_edit_need_root)
                return@launch
            }

            val files = dropboxCrashEditor.listFiles()

            if (files.isEmpty()) {
                binding.crashSelfcheckStatus.setText(Strings.crash_selfcheck_dropbox_empty)
                return@launch
            }

            val labels = ArrayList<String>(files.size + 1)

            labels.add(getString(Strings.crash_selfcheck_dropbox_edit_new))

            for (file in files) labels.add(file.name)

            binding.crashSelfcheckStatus.setText(
                getString(Strings.crash_selfcheck_dropbox_found, files.size),
            )

            MaterialAlertDialogBuilder(this@CrashSelfTestActivity)
                .setTitle(Strings.crash_selfcheck_dropbox_edit)
                .setItems(labels.toTypedArray()) { _, which ->
                    if (which == 0) {
                        promptNewDropboxEntry()
                    } else {
                        promptDropboxActions(files[which - 1])
                    }
                }
                .setNegativeButton(Strings.close, null)
                .show()
        }
    }

    private fun promptDropboxActions(file: DropboxFileEntry) {
        job = lifecycleScope.launch {
            val actions = ArrayList<String>(3)

            actions.add(getString(Strings.crash_selfcheck_dropbox_edit_modify))
            actions.add(getString(Strings.crash_selfcheck_dropbox_edit_delete))

            val backup = dropboxCrashEditor.hasBackup(file.name)

            if (backup) actions.add(getString(Strings.crash_selfcheck_dropbox_edit_restore))

            MaterialAlertDialogBuilder(this@CrashSelfTestActivity)
                .setTitle(file.name)
                .setItems(actions.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> promptEditDropboxEntry(file)
                        1 -> confirmDeleteDropboxEntry(file)
                        2 -> runDropboxEdit { dropboxCrashEditor.restore(file.name) }
                    }
                }
                .setNegativeButton(Strings.close, null)
                .show()
        }
    }

    private fun promptNewDropboxEntry() {
        val tag = EditText(this).apply {
            setHint(Strings.crash_selfcheck_dropbox_edit_tag_hint)
            setSingleLine(true)
        }
        val body = EditText(this).apply {
            setHint(Strings.crash_selfcheck_dropbox_edit_body_hint)
            minLines = 6
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, 0)
            addView(tag)
            addView(body)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.crash_selfcheck_dropbox_edit_new)
            .setView(layout)
            .setPositiveButton(Strings.create) { _, _ ->
                val name = tag.text?.toString()?.trim().orEmpty()
                val text = body.text?.toString().orEmpty()

                runDropboxEdit { dropboxCrashEditor.create(name, System.currentTimeMillis(), text) }
            }
            .setNegativeButton(Strings.close, null)
            .show()
    }

    private fun promptEditDropboxEntry(file: DropboxFileEntry) {
        job = lifecycleScope.launch {
            val current = dropboxCrashEditor.readBody(file.name)
            val body = EditText(this@CrashSelfTestActivity).apply {
                setHint(Strings.crash_selfcheck_dropbox_edit_body_hint)
                minLines = 8
                setText(current)
            }

            val layout = LinearLayout(this@CrashSelfTestActivity).apply {
                orientation = LinearLayout.VERTICAL
                val padding = (16 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding / 2, padding, 0)
                addView(body)
            }

            MaterialAlertDialogBuilder(this@CrashSelfTestActivity)
                .setTitle(file.name)
                .setView(layout)
                .setPositiveButton(Strings.crash_selfcheck_dropbox_edit_modify) { _, _ ->
                    val text = body.text?.toString().orEmpty()

                    runDropboxEdit { dropboxCrashEditor.overwrite(file.name, text) }
                }
                .setNegativeButton(Strings.close, null)
                .show()
        }
    }

    private fun confirmDeleteDropboxEntry(file: DropboxFileEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.crash_selfcheck_dropbox_edit_delete)
            .setMessage(getString(Strings.crash_selfcheck_dropbox_edit_delete_confirm, file.name))
            .setPositiveButton(Strings.delete) { _, _ ->
                runDropboxEdit { dropboxCrashEditor.delete(file.name) }
            }
            .setNegativeButton(Strings.close, null)
            .show()
    }

    private fun runDropboxEdit(action: suspend () -> DropboxEditResult) {
        job = lifecycleScope.launch {
            val result = try {
                action()
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable

                DropboxEditResult.Failure(throwable.message ?: throwable.javaClass.simpleName)
            }

            val text = when (result) {
                is DropboxEditResult.Success ->
                    getString(Strings.crash_selfcheck_dropbox_edit_done, result.message)
                is DropboxEditResult.Failure ->
                    getString(Strings.crash_selfcheck_dropbox_edit_failed, result.message)
            }

            binding.crashSelfcheckStatus.setText(text)
            binding.crashSelfcheckOutput.text = text
        }
    }
}
