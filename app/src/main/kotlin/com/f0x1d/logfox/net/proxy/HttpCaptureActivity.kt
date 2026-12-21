package com.f0x1d.logfox.net.proxy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.R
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
        binding.buttonRepair.setOnClickListener { repairSystemProxy() }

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

        // Only while there is nothing running: a leftover backup means a capture was killed
        // while `http_proxy` still pointed at our loopback port, and the device has no network
        binding.buttonRepair.isVisible = status.backup != null && !status.running
    }

    /**
     * Puts the original system proxy back by hand.
     *
     * The service already does this when it starts and when it stops, and the application does
     * it on start ([HttpCaptureState.repairIfNeeded]) - but a user whose device has no network
     * at all must not have to start a capture just to undo one.
     */
    private fun repairSystemProxy() {
        lifecycleScope.launch {
            val terminal = runCatching { getSelectedTerminalUseCase() }.getOrNull()

            if (terminal == null) {
                toast(Strings.http_proxy_error_no_terminal)

                return@launch
            }

            // ensureAccess, not isSupported: putting the proxy back is an explicit user action
            val access = runCatching { terminal.ensureAccess() }.getOrDefault(false)

            if (!access) {
                toast(Strings.http_proxy_error_no_terminal)

                return@launch
            }

            val repaired = runCatching { state.repairIfNeeded(terminal) }.getOrDefault(false)

            state.clearError()

            toast(if (repaired) Strings.http_proxy_repair_done else Strings.http_proxy_repair_failed)
        }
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
        append(transaction.method ?: getString(Strings.http_proxy_row_none)).append(' ').append(transaction.url).append('\n')

        when (transaction.kind) {
            HttpTransaction.Kind.HTTPS_TUNNEL ->
                append(getString(Strings.http_proxy_kind_tunnel))

            HttpTransaction.Kind.CONNECT_FAILED ->
                append(getString(Strings.http_proxy_kind_connect_failed))

            HttpTransaction.Kind.HTTP ->
                append(transaction.statusCode?.toString() ?: getString(Strings.http_proxy_row_none))
        }

        append("  ").append(formatDuration(this@HttpCaptureActivity, transaction.durationMs))

        transaction.contentType?.let { contentType ->
            append("  ").append(contentType)
        }

        append('\n')
        append("↑ ").append(formatBytes(this@HttpCaptureActivity, transaction.reqBytes))
        append("  ")
        append("↓ ").append(formatBytes(this@HttpCaptureActivity, transaction.respBytes))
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
 * [submitList] diffs against what is on screen instead of calling `notifyDataSetChanged()`: the
 * store republishes the whole (newest first) list every 200 ms while a capture runs, and rebinding
 * every visible row five times a second made a busy proxy scroll like a slideshow. The store only
 * ever prepends a row and only ever drops from the tail, so the diff is a lookup plus two range
 * notifications - no DiffUtil, no per-emission copy.
 */
private class HttpTransactionsAdapter(
    private val onClick: (HttpTransaction) -> Unit,
) : RecyclerView.Adapter<HttpTransactionsAdapter.Holder>() {

    private val items = ArrayList<HttpTransaction>()

    fun submitList(list: List<HttpTransaction>) {
        // Same size and same head: nothing was captured and nothing was dropped
        if (items.size == list.size && (list.isEmpty() || items.first().id == list.first().id)) return

        val oldSize = items.size

        val added = if (oldSize == 0) list.size else indexOfId(list, items.first().id)

        // `-1`: the row that was on screen is gone (the list was cleared, or the ring buffer
        // wrapped past a paused collector). A full rebind is rare and always correct
        if (added < 0) {
            replaceAll(list)

            return
        }

        val kept = minOf(oldSize, list.size - added)

        for (index in 0 until kept) {
            if (items[index].id != list[added + index].id) {
                replaceAll(list)

                return
            }
        }

        val removed = oldSize - kept

        if (added == 0 && removed == 0) return

        if (added > 0) items.addAll(0, list.subList(0, added))

        if (removed > 0) items.subList(added + kept, items.size).clear()

        if (added > 0) notifyItemRangeInserted(0, added)

        if (removed > 0) notifyItemRangeRemoved(added + kept, removed)
    }

    private fun replaceAll(list: List<HttpTransaction>) {
        items.clear()
        items.addAll(list)

        notifyDataSetChanged()
    }

    private fun indexOfId(list: List<HttpTransaction>, id: Long): Int {
        for (index in list.indices) {
            if (list[index].id == id) return index
        }

        return -1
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

        fun bind(transaction: HttpTransaction) {
            val context = binding.root.context
            val none = context.getString(Strings.http_proxy_row_none)

            binding.textMethod.text = transaction.method ?: none
            binding.textHost.text = transaction.authority
            binding.textPath.text = transaction.path ?: transaction.kind.name
            binding.textStatus.text = when {
                transaction.statusCode != null -> transaction.statusCode.toString()
                transaction.failed -> context.getString(Strings.http_proxy_row_error)
                else -> none
            }
            binding.textStatus.setTextColor(statusColor(context, transaction))
            binding.textTime.text = timeText(transaction.timestamp)
            binding.textSize.text = formatBytes(context, transaction.respBytes)
            binding.textDuration.text = formatDuration(context, transaction.durationMs)
            binding.root.setOnClickListener { onClick(transaction) }
        }
    }
}

/**
 * `HH:mm:ss` of a row timestamp, one formatter per thread instead of one per view holder: a
 * scrolling list allocated a SimpleDateFormat (and its calendar) for every recycled row that was
 * bound, and the formatter only ever runs on the thread that binds.
 */
private object RowTimeFormat {

    private val formatters = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    fun format(timestamp: Long): String {
        val formatter: SimpleDateFormat = formatters.get()!!

        return formatter.format(Date(timestamp))
    }
}

private fun timeText(timestamp: Long): String = RowTimeFormat.format(timestamp)

private fun statusColor(context: Context, transaction: HttpTransaction): Int {
    if (transaction.failed) return ContextCompat.getColor(context, R.color.net148_status_error)

    val code = transaction.statusCode
        ?: return ContextCompat.getColor(context, R.color.net148_status_neutral)

    val color = when {
        code in 200..299 -> R.color.net148_status_ok
        code in 300..399 -> R.color.net148_status_redirect
        code in 400..499 -> R.color.net148_status_client_error
        code >= 500 -> R.color.net148_status_error
        else -> R.color.net148_status_neutral
    }

    return ContextCompat.getColor(context, color)
}

private fun formatBytes(context: Context, bytes: Long): String = when {
    bytes < 0 -> context.getString(Strings.http_proxy_row_none)
    bytes < 1024 -> context.getString(Strings.http_proxy_size_bytes, bytes)
    bytes < 1024 * 1024 -> context.getString(Strings.http_proxy_size_kb, bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 ->
        context.getString(Strings.http_proxy_size_mb, bytes / (1024.0 * 1024.0))
    else ->
        context.getString(Strings.http_proxy_size_gb, bytes / (1024.0 * 1024.0 * 1024.0))
}

private fun formatDuration(context: Context, ms: Long): String = when {
    ms < 0 -> context.getString(Strings.http_proxy_row_none)
    ms < 1000 -> context.getString(Strings.http_proxy_duration_ms, ms)
    ms < 60_000 -> context.getString(Strings.http_proxy_duration_seconds, ms / 1000.0)
    else -> context.getString(Strings.http_proxy_duration_minutes, ms / 60_000.0)
}
