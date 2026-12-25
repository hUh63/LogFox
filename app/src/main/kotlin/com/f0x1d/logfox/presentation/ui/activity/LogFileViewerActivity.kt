package com.f0x1d.logfox.presentation.ui.activity

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.f0x1d.logfox.R
import com.f0x1d.logfox.core.context.shareIntent
import com.f0x1d.logfox.core.context.shareUriIntent
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityLogFileViewerBinding
import com.f0x1d.logfox.feature.strings.Strings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shows a log file that was opened from another app (file manager, mail client, ...)
 *
 * F0x1d/LogFox#235: opening exported/saved log files from outside of the app was
 * removed at some point, so the app did not even show up as a handler for *.log files.
 */
class LogFileViewerActivity : AppCompatActivity() {

    private companion object {
        // Keep in memory something sane, huge files are truncated instead of crashing
        // 8 MB cut off most exported logs. Reading is streamed and the *render* cap below still
        // protects the UI thread, so the file can be much larger than what is drawn at once.
        private val MAX_BYTES: Int = if (Runtime.getRuntime().maxMemory() >= 512L * 1024 * 1024) {
            64 * 1024 * 1024
        } else {
            32 * 1024 * 1024
        }

        // A byte budget is not a memory budget: the bytes end up in a UTF-16 String, which takes
        // up to twice their size, and they are alive at the same time as the byte array they
        // were decoded from. MAX_BYTES of text was ~200 MB of heap for a 64 MB file - this
        // activity is exported and can be handed *any* file by any app, so a "cannot open" toast
        // is the only acceptable answer to a too large one, not an OutOfMemoryError. The
        // character budget bounds the String itself (a character never consumes fewer bytes than
        // it is worth, so stopping at MAX_CHARS bytes stops at no more than MAX_CHARS chars).
        private val MAX_CHARS: Int =
            if (Runtime.getRuntime().maxMemory() >= 512L * 1024 * 1024) 8_000_000 else 4_000_000

        /** Whichever of the two limits is smaller: both have to hold. */
        private val READ_BUDGET_BYTES: Int = minOf(MAX_BYTES, MAX_CHARS)

        // TextView layout is O(n) and it was done twice (two views). Rendering multi-megabyte
        // text on the main thread froze the screen, so the preview stays capped - but 500k was
        // frequently hit by real exported logs, so a device with a large heap gets twice that.
        private val MAX_RENDER_CHARS: Int =
            if (Runtime.getRuntime().maxMemory() >= 512L * 1024 * 1024) 1_000_000 else 500_000

        private const val KEY_WRAPPED = "wrapped"
        private const val KEY_TRUNCATION_NOTIFIED = "truncation_notified"
    }

    private val viewModel: LogFileViewerViewModel by viewModels()

    private lateinit var binding: ActivityLogFileViewerBinding

    private var fileContent: String? = null
    private var renderedText: String? = null
    private var wrapped = true

    // Loading a second file (or re-creating the activity) used to start a parallel read: the
    // slower, older one could win and show file A's text under file B's title
    private var loadJob: Job? = null
    private var titleJob: Job? = null
    private var truncationNotified = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityLogFileViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.log_file_wrap_lines_item -> {
                    wrapped = !wrapped

                    item.isChecked = wrapped

                    applyWrap()
                    true
                }

                R.id.log_file_share_item -> {
                    // The file itself is shared: a real log does not fit into an intent extra
                    // (binder transaction limit) and the resulting failure was swallowed
                    val uri = intent?.data

                    if (uri != null) {
                        shareUriIntent(uri)
                    } else {
                        fileContent?.let { shareIntent(it) }
                    }

                    true
                }

                else -> false
            }
        }

        wrapped = savedInstanceState?.getBoolean(KEY_WRAPPED, true) ?: true
        truncationNotified = savedInstanceState?.getBoolean(KEY_TRUNCATION_NOTIFIED) ?: false

        applyWrap()
        restoreOrLoad(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putBoolean(KEY_WRAPPED, wrapped)
        outState.putBoolean(KEY_TRUNCATION_NOTIFIED, truncationNotified)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        // Without setIntent() a process recreation after onNewIntent restored the old URI
        setIntent(intent)

        restoreOrLoad(intent)
    }

    private fun restoreOrLoad(intent: Intent?) {
        val uri = intent?.data

        // content:// only: a file:// URI let any app make LogFox open (and render) a private
        // path with its own uid
        if (uri == null || uri.scheme != "content") {
            finish()
            return
        }

        loadTitle(uri)

        // A rotation keeps the ViewModel, so skip both the disk read and the text layout
        if (viewModel.loadedUri == uri && viewModel.content != null) {
            applyContent(viewModel.content!!, notifyTruncation = false)
            return
        }

        load(intent)
    }

    private fun loadTitle(uri: Uri) {
        // The last path segment is available immediately; ContentResolver.query goes through the
        // provider's process and a slow/hung provider used to freeze the UI on open, so the
        // resolved display name is applied asynchronously
        binding.toolbar.title = uri.lastPathSegment ?: getString(Strings.app_name)

        titleJob?.cancel()
        titleJob = lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) { displayName(uri) }

            if (this@LogFileViewerActivity.intent?.data != uri) return@launch

            binding.toolbar.title = name
        }
    }

    private fun applyContent(content: String, notifyTruncation: Boolean, truncatedOnRead: Boolean = false) {
        fileContent = content
        viewModel.loadedUri = intent?.data
        viewModel.content = content

        // Either the read stopped at its budget or the render does: in both cases the user is
        // looking at the beginning of a file that had more in it
        val tooLarge = truncatedOnRead || content.length > MAX_RENDER_CHARS

        renderedText = if (content.length > MAX_RENDER_CHARS) content.take(MAX_RENDER_CHARS) else content

        if (tooLarge && notifyTruncation && !truncationNotified) {
            truncationNotified = true

            toast(Strings.file_too_large_to_render)
        }

        renderText()
    }

    private fun applyWrap() {
        binding.logText.isVisible = wrapped
        binding.logTextScrollableContainer.isVisible = wrapped.not()

        binding.toolbar.menu.findItem(R.id.log_file_wrap_lines_item).isChecked = wrapped

        renderText()
    }

    private fun renderText() {
        val text = renderedText ?: return

        // Only the visible TextView receives the text, the other one stays empty until the
        // wrap toggle swaps them
        if (wrapped) {
            binding.logText.text = text
            binding.logTextScrollable.text = null
        } else {
            binding.logTextScrollable.text = text
            binding.logText.text = null
        }
    }

    private fun load(intent: Intent?) {
        val uri = intent?.data

        // content:// only: a file:// URI let any app make LogFox open (and render) a private
        // path with its own uid
        if (uri == null || uri.scheme != "content") {
            finish()
            return
        }

        loadTitle(uri)

        loadJob?.cancel()

        loadJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { readContent(uri) }

            // A newer intent or another activity instance superseded this load: read the
            // activity's current intent, not the `intent` parameter that shadowed it (the
            // check was comparing the parameter to itself and never returned)
            if (this@LogFileViewerActivity.intent?.data != uri) return@launch

            if (result == null) {
                toast(Strings.cannot_open_file)
                finish()
                return@launch
            }

            applyContent(result.content, notifyTruncation = true, truncatedOnRead = result.truncated)
        }
    }

    private fun displayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)

                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
    }.getOrNull() ?: uri.lastPathSegment ?: getString(Strings.app_name)

    /** What the read produced: the text and whether the file had more than the budget. */
    private class ReadResult(val content: String, val truncated: Boolean)

    private fun readContent(uri: Uri): ReadResult? = runCatching {
        // A provider that knows the size answers before a single byte is read; the budget below
        // is what actually bounds the read when it does not
        val sizeFromProvider = declaredSize(uri)

        contentResolver.openInputStream(uri)?.use { inputStream ->
            val buffer = ByteArray(64 * 1024)
            val output = java.io.ByteArrayOutputStream()
            var reachedEof = false

            while (true) {
                val read = inputStream.read(buffer)

                if (read < 0) {
                    reachedEof = true

                    break
                }

                output.write(buffer, 0, read)

                // Stops at the budget instead of at the end of the file: the rest is never read
                // into memory at all
                if (output.size() >= READ_BUDGET_BYTES) break
            }

            ReadResult(
                content = decodeUtf8(output.toByteArray()),
                truncated = !reachedEof || sizeFromProvider > READ_BUDGET_BYTES,
            )
        }
    }.getOrNull()

    /** The size the provider declares for [uri], `-1` when it does not know (or refuses). */
    private fun declaredSize(uri: Uri): Long = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)

            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else -1L
        }
    }.getOrNull() ?: -1L

private fun decodeUtf8(bytes: ByteArray): String {
    // The read cap may land in the middle of a multi-byte character. Walking back over
    // continuation bytes alone was not enough: when the tail held a COMPLETE character it
    // dropped that character, and when the tail was a truncated one it left the lead byte in
    // and produced a replacement character. Locate the last lead byte and check whether the
    // bytes after it are enough for the whole sequence.
    var endIndex = bytes.size
    var leadIndex = endIndex - 1

    while (leadIndex >= 0 && (bytes[leadIndex].toInt() and 0xC0) == 0x80) leadIndex--

    // No lead byte at all means the buffer holds malformed/continuation-only data: decoding
    // everything (with replacement characters) beats returning an empty document.
    if (leadIndex < 0) return bytes.decodeToString()

    val lead = bytes[leadIndex].toInt() and 0xFF
    val sequenceLength = when {
        lead < 0x80 -> 1
        lead and 0xE0 == 0xC0 -> 2
        lead and 0xF0 == 0xE0 -> 3
        lead and 0xF8 == 0xF0 -> 4
        else -> 1
    }

    if (endIndex - leadIndex < sequenceLength) endIndex = leadIndex

    // A truncated single sequence at the very start would otherwise decode to an empty string
    if (endIndex <= 0) return bytes.decodeToString()

    return bytes.decodeToString(endIndex = endIndex)
}
}
