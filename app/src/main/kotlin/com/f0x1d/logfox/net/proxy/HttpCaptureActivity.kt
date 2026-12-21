package com.f0x1d.logfox.net.proxy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityHttpCaptureBinding
import com.f0x1d.logfox.databinding.ItemHttpTransactionBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.feature.terminals.api.domain.GetSelectedTerminalUseCase
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * The page behind the HTTP proxy capture: shows whether the local proxy is running and which
 * system proxy is set, and lists what was captured.
 *
 * The service owns the state ([ProxyCaptureService]) and the transactions live in
 * [HttpTransactionStore]; this page only renders both and asks the service to start or stop.
 * Tapping a row opens the (masked) headers and the body preview, and the whole detail can be
 * copied - credentials never reach the clipboard because the masking happens in
 * [HttpTransaction].
 */
@AndroidEntryPoint
class HttpCaptureActivity : AppCompatActivity() {

    @Inject
    lateinit var store: HttpTransactionStore

    @Inject
    lateinit var state: HttpCaptureState

    @Inject
    lateinit var getSelectedTerminalUseCase: GetSelectedTerminalUseCase

    private lateinit var binding: ActivityHttpCaptureBinding

    private val adapter = HttpTransactionsAdapter { transaction -> showDetails(transaction) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityHttpCaptureBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter
        binding.buttonToggle.setOnClickListener { toggle() }
        binding.buttonClear.setOnClickListener { store.clear() }

        collect()
    }

    private fun collect() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    store.transactions.collect { list ->
                        adapter.submitList(list)

                        binding.textEmpty.isVisible = list.isEmpty()
                    }
                }

                launch {
                    combine(
                        state.running,
                        state.port,
                        state.proxySet,
                        state.lastError,
                        state.backup,
                    ) { running, port, proxySet, error, backup ->
                        Status(running, port, proxySet, error, backup)
                    }.collect { status -> render(status) }
                }
            }
        }
    }

    private fun render(status: Status) {
        binding.buttonToggle.text =
            getString(if (status.running) Strings.http_proxy_stop else Strings.http_proxy_start)

        binding.textRunning.text =
            getString(if (status.running) Strings.http_proxy_status_running else Strings.http_proxy_status_stopped)

        binding.textPort.text = if (status.port > 0) {
            getString(Strings.http_proxy_status_port, status.port)
        } else {
            getString(Strings.http_proxy_status_port_none)
        }

        binding.textProxy.text = if (status.proxySet && status.port > 0) {
            getString(Strings.http_proxy_status_proxy_set, status.port)
        } else {
            getString(Strings.http_proxy_status_proxy_not_set)
        }

        binding.textBackup.text = status.backup?.let { backup ->
            getString(Strings.http_proxy_status_backup, backup)
        } ?: getString(Strings.http_proxy_status_backup_none)

        binding.textError.isVisible = status.error != null
        binding.textError.text = status.error.orEmpty()
    }

    /**
     * Starts the service, or stops it.
     *
     * The terminal is checked here too: without one the service could not set the system proxy,
     * and starting it only to stop it again would flash a notification for nothing.
     */
    private fun toggle() {
        if (state.running.value) {
            state.clearError()
            ProxyCaptureService.stop(this)

            return
        }

        lifecycleScope.launch {
            // ensureAccess, not isSupported: this is an explicit user action, so the backend
            // is allowed to show its own prompt (Shizuku / root)
            val access = runCatching { getSelectedTerminalUseCase().ensureAccess() }.getOrDefault(false)

            if (!access) {
                state.failed(getString(Strings.http_proxy_error_no_terminal))
                toast(Strings.http_proxy_error_no_terminal)

                return@launch
            }

            state.clearError()

            ProxyCaptureService.start(this@HttpCaptureActivity)
        }
    }

    // ---------------------------------------------------------------- details

    private fun showDetails(transaction: HttpTransaction) {
        val details = describe(transaction)
        val message = if (details.length > MAX_DIALOG_CHARS) {
            details.take(MAX_DIALOG_CHARS) + "\n" + getString(Strings.http_proxy_details_truncated)
        } else {
            details
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.http_proxy_details_title)
            .setMessage(message)
            .setNeutralButton(Strings.http_proxy_details_copy) { _, _ -> copyText(details) }
            .setPositiveButton(Strings.http_proxy_details_close, null)
            .show()
    }

    /** The text shown in the dialog and copied to the clipboard. Headers are already masked. */
    private fun describe(transaction: HttpTransaction): String = buildString {
        append(transaction.method ?: "-").append(' ').append(transaction.url).append('\n')

        when (transaction.kind) {
            HttpTransaction.Kind.HTTPS_TUNNEL ->
                append(getString(Strings.http_proxy_kind_tunnel))

            HttpTransaction.Kind.CONNECT_FAILED ->
                append(getString(Strings.http_proxy_kind_connect_failed))

            HttpTransaction.Kind.HTTP ->
                append(transaction.statusCode?.toString() ?: "-")
        }

        append("  ").append(formatDuration(transaction.durationMs))

        transaction.contentType?.let { contentType ->
            append("  ").append(contentType)
        }

        append('\n')
        append("↑ ").append(formatBytes(transaction.reqBytes))
        append("  ")
        append("↓ ").append(formatBytes(transaction.respBytes))
        append('\n')

        transaction.error?.let { error ->
            append('\n').append(getString(Strings.http_proxy_details_error, error)).append('\n')
        }

        if (transaction.reqHeaders.isNotEmpty()) {
            appendHeaderBlock(
                title = getString(Strings.http_proxy_details_request_headers),
                headers = transaction.maskedReqHeaders,
            )
        }

        if (transaction.respHeaders.isNotEmpty()) {
            appendHeaderBlock(
                title = getString(Strings.http_proxy_details_response_headers),
                headers = transaction.maskedRespHeaders,
            )
        }

        append('\n').append(getString(Strings.http_proxy_details_body)).append('\n')

        val preview = transaction.bodyPreview

        if (preview.isNullOrEmpty()) {
            append(getString(Strings.http_proxy_details_body_none))
        } else {
            append(preview)

            if (transaction.bodyTruncated) {
                append('\n').append(getString(Strings.http_proxy_details_truncated))
            }
        }
    }

    private fun StringBuilder.appendHeaderBlock(title: String, headers: List<Pair<String, String>>) {
        append('\n').append(title).append('\n')

        headers.forEach { (name, value) ->
            append("  ").append(name).append(": ")
            append(value.take(MAX_HEADER_VALUE_CHARS)).append('\n')
        }
    }

    private fun copyText(text: String) {
        val copied = runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("LogFox", text))
        }.isSuccess

        toast(if (copied) getString(Strings.http_proxy_copied) else getString(Strings.error, "clipboard"))
    }

    private class Status(
        val running: Boolean,
        val port: Int,
        val proxySet: Boolean,
        val error: String?,
        val backup: String?,
    )

    private companion object {
        /** Longest text an AlertDialog message accepts before it gets unusable. */
        const val MAX_DIALOG_CHARS = 16_000

        const val MAX_HEADER_VALUE_CHARS = 400
    }
}

/**
 * One row per captured transaction: method, host, status (coloured), path, time, size and
 * duration.
 *
 * [submitList] ignores an emission that does not change the first row: the store publishes the
 * whole list, and a proxy that keeps capturing would otherwise re-layout the list every 200 ms
 * even when the visible rows are the same.
 */
private class HttpTransactionsAdapter(
    private val onClick: (HttpTransaction) -> Unit,
) : RecyclerView.Adapter<HttpTransactionsAdapter.Holder>() {

    private val items = ArrayList<HttpTransaction>()

    fun submitList(list: List<HttpTransaction>) {
        if (items.size == list.size && items.firstOrNull()?.id == list.firstOrNull()?.id) return

        items.clear()
        items.addAll(list)

        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(
            binding = ItemHttpTransactionBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            ),
            onClick = onClick,
        )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    class Holder(
        private val binding: ItemHttpTransactionBinding,
        private val onClick: (HttpTransaction) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        fun bind(transaction: HttpTransaction) {
            binding.textMethod.text = transaction.method ?: "-"
            binding.textHost.text = transaction.authority
            binding.textPath.text = transaction.path ?: transaction.kind.name
            binding.textStatus.text = when {
                transaction.statusCode != null -> transaction.statusCode.toString()
                transaction.failed -> "ERR"
                else -> "-"
            }
            binding.textStatus.setTextColor(statusColor(transaction))
            binding.textTime.text = timeFormat.format(Date(transaction.timestamp))
            binding.textSize.text = formatBytes(transaction.respBytes)
            binding.textDuration.text = formatDuration(transaction.durationMs)
            binding.root.setOnClickListener { onClick(transaction) }
        }
    }
}

// ARGB colours instead of theme attributes: the status is a semantic colour (green / red) the
// Material scheme has no slot for
private val COLOR_OK = 0xFF43A047.toInt()
private val COLOR_REDIRECT = 0xFF1E88E5.toInt()
private val COLOR_CLIENT_ERROR = 0xFFFB8C00.toInt()
private val COLOR_ERROR = 0xFFE53935.toInt()
private val COLOR_NEUTRAL = 0xFF9E9E9E.toInt()

private fun statusColor(transaction: HttpTransaction): Int {
    if (transaction.failed) return COLOR_ERROR

    val code = transaction.statusCode ?: return COLOR_NEUTRAL

    return when {
        code in 200..299 -> COLOR_OK
        code in 300..399 -> COLOR_REDIRECT
        code in 400..499 -> COLOR_CLIENT_ERROR
        code >= 500 -> COLOR_ERROR
        else -> COLOR_NEUTRAL
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 0 -> "-"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

private fun formatDuration(ms: Long): String = when {
    ms < 0 -> "-"
    ms < 1000 -> "$ms ms"
    ms < 60_000 -> String.format(Locale.US, "%.2f s", ms / 1000.0)
    else -> String.format(Locale.US, "%.1f min", ms / 60_000.0)
}
