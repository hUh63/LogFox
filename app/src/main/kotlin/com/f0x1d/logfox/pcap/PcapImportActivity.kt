package com.f0x1d.logfox.pcap

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.databinding.ActivityPcapImportBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * The screen of the pcap import: pick a capture with the system picker, watch it being parsed and
 * read what came out of it (DNS records, HTTP transactions, TCP streams).
 *
 * The file is opened through SAF, so no storage permission is needed and the app never has to
 * know where the file actually lives. The parse itself runs in [PcapStore]'s own scope: rotating
 * the screen must not kill a 60 MB import, and the screen only follows the progress and the
 * result of it.
 */
/** At most this many parser notes are rendered in the summary line. */
private const val SUMMARY_MAX_NOTES = 6

@AndroidEntryPoint
class PcapImportActivity : AppCompatActivity() {

    private enum class Kind { ALL, DNS, HTTP, TCP }

    @Inject
    lateinit var store: PcapStore

    private lateinit var binding: ActivityPcapImportBinding

    private val adapter = PcapRowAdapter(::showDetails)

    private var lastResult: PcapResult? = null

    private var kind: Kind = Kind.ALL

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) startImport(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityPcapImportBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.pcapToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.pcapRowsList.layoutManager = LinearLayoutManager(this)
        binding.pcapRowsList.adapter = adapter

        binding.pcapChooseButton.setOnClickListener { chooseFile() }
        binding.pcapCancelButton.setOnClickListener { store.cancelImport() }
        binding.pcapClearButton.setOnClickListener { store.clear() }

        binding.pcapCancelButton.isEnabled = false

        binding.pcapFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            kind = when (checkedIds.firstOrNull()) {
                binding.pcapChipDns.id -> Kind.DNS
                binding.pcapChipHttp.id -> Kind.HTTP
                binding.pcapChipTcp.id -> Kind.TCP
                else -> Kind.ALL
            }

            render()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    store.result.collect { result ->
                        lastResult = result

                        render()
                    }
                }

                launch { store.progress.collect { progress -> renderProgress(progress) } }

                launch { store.error.collect { error -> renderError(error) } }
            }
        }
    }

    /**
     * A wildcard MIME filter on purpose: a capture has no registered MIME type on most devices,
     * and a picker filtered to `application/octet-stream` hides every `.pcap` a PCAPdroid
     * export produced.
     */
    private fun chooseFile() {
        try {
            openDocument.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "no document picker on this device")

            toast(getString(Strings.pcap_import_no_picker))
        }
    }

    private fun startImport(uri: Uri) {
        // The display name and the size are metadata: a provider that refuses the query only
        // costs the name in the progress line, not the import. The query itself is a binder call
        // into the provider - it runs on the IO pool, never on the thread that just received the
        // picker result (a slow provider, a cloud document, was a visible stall on the first frame)
        lifecycleScope.launch {
            val metadata = withContext(Dispatchers.IO) { queryMetadata(uri) }

            val resolver = applicationContext.contentResolver

            store.startImport(sourceName = metadata.first, fileSize = metadata.second) {
                resolver.openInputStream(uri)
            }
        }
    }

    /** `DISPLAY_NAME` and `SIZE` of the picked document, `null` when the provider does not tell. */
    private fun queryMetadata(uri: Uri): Pair<String?, Long?> {
        val resolver = applicationContext.contentResolver

        var name: String? = null
        var size: Long? = null

        try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)

                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) {
                        name = cursor.getString(nameColumn)
                    }

                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) {
                        size = cursor.getLong(sizeColumn)
                    }
                }
            }
        } catch (throwable: Throwable) {
            Timber.d(throwable, "the document provider did not answer the metadata query")
        }

        return name to size
    }

    private fun render() {
        val result = lastResult
        val rows = if (result == null) emptyList() else rowsOf(result)

        adapter.submitList(rows)

        binding.pcapEmpty.isVisible = rows.isEmpty()
        binding.pcapStats.text = describeSummary(result?.summary)
    }

    private fun rowsOf(result: PcapResult): List<PcapRow> = buildList {
        if (kind == Kind.ALL || kind == Kind.DNS) {
            result.dns.forEach { record -> add(PcapRow.Dns(record)) }
        }

        if (kind == Kind.ALL || kind == Kind.HTTP) {
            result.http.forEach { transaction -> add(PcapRow.Http(transaction)) }
        }

        if (kind == Kind.ALL || kind == Kind.TCP) {
            result.streams.forEach { stream -> add(PcapRow.Stream(stream)) }
        }
    }

    private fun describeSummary(summary: PcapSummary?): CharSequence {
        if (summary == null) return ""

        val stats = getString(
            Strings.pcap_import_stats,
            summary.packets,
            summary.addresses,
            summary.dnsRecords,
            summary.httpTransactions,
            summary.tcpStreams,
        )

        val first = summary.firstTimestampMs
        val last = summary.lastTimestampMs

        return buildString {
            append(stats)

            if (first != null && last != null) {
                append('\n')
                append(
                    getString(
                        Strings.pcap_import_stats_range,
                        PcapFormat.clock(first),
                        PcapFormat.clock(last),
                    ),
                )
            }

            // What the file actually is (format / link type / byte order) and how much of it
            // was cut: a partial import must never look like a complete one
            if (summary.format.isNotEmpty() || summary.linkTypeName.isNotEmpty()) {
                append('\n')
                append(
                    getString(
                        Strings.pcap_import_stats_format,
                        summary.format.ifEmpty { "?" },
                        summary.linkTypeName.ifEmpty { "link ${summary.linkType}" },
                        summary.byteOrder.ifEmpty { "?" },
                    ),
                )
            }

            append('\n')
            append(
                getString(
                    Strings.pcap_import_stats_limits,
                    summary.fragments,
                    summary.truncatedPackets,
                ),
            )

            if (summary.stoppedEarly) {
                append('\n')
                append(getString(Strings.pcap_import_stopped_early))
            }

            if (summary.notes.isNotEmpty()) {
                append('\n')
                append(getString(Strings.pcap_import_notes_title))
                append(':')

                for (note in summary.notes.take(SUMMARY_MAX_NOTES)) {
                    append('\n')
                    append(getString(Strings.pcap_import_note_item, note))
                }

                val rest = summary.notes.size - SUMMARY_MAX_NOTES

                if (rest > 0) {
                    append('\n')
                    append(getString(Strings.pcap_import_note_item, "… (+$rest)"))
                }
            }
        }
    }

    private fun renderProgress(progress: PcapProgress?) {
        binding.pcapChooseButton.isEnabled = progress == null
        binding.pcapCancelButton.isEnabled = progress != null

        if (progress == null) return

        val size = progress.fileSize

        binding.pcapStats.text = if (size != null && size > 0) {
            getString(
                Strings.pcap_import_progress,
                PcapFormat.bytes(progress.bytesRead),
                progress.packets,
            )
        } else {
            getString(Strings.pcap_import_progress_unknown, progress.packets)
        }
    }

    private fun renderError(error: String?) {
        if (error == null) return

        binding.pcapStats.text = getString(Strings.pcap_import_failed, error)

        toast(getString(Strings.pcap_import_failed, error))
    }

    private fun showDetails(row: PcapRow) {
        MaterialAlertDialogBuilder(this)
            .setTitle(Strings.pcap_detail_title)
            .setMessage(describe(row))
            .setPositiveButton(Strings.pcap_detail_close, null)
            .show()
    }

    private fun describe(row: PcapRow): CharSequence = when (row) {
        is PcapRow.Dns -> describeDns(row.record)
        is PcapRow.Http -> describeHttp(row.transaction)
        is PcapRow.Stream -> describeStream(row.stream)
    }

    private fun describeDns(record: PcapDnsRecord): CharSequence = buildString {
        append("name: ").append(record.name).append('\n')
        append("type: ").append(record.typeName.ifEmpty { "?" }).append('\n')
        append("time: ").append(PcapFormat.dateTime(record.timestampMs)).append('\n')
        append("client: ").append(record.clientAddress).append(':')
            .append(record.clientPort).append('\n')
        append("server: ").append(record.serverAddress).append(':')
            .append(record.serverPort).append('\n')
        append("id: 0x").append(record.transactionId.toString(16)).append('\n')

        if (record.isResponse) {
            append("rcode: ").append(record.rcode).append('\n')
            append("ttl: ").append(record.ttl).append('\n')

            if (record.addresses.isNotEmpty()) {
                append("answer: ").append(record.addresses.joinToString(", ")).append('\n')
            }

            record.cname?.let { cname -> append("cname: ").append(cname).append('\n') }
        }
    }.trimEnd()

    private fun describeHttp(transaction: PcapHttpTransaction): CharSequence = buildString {
        append(transaction.method ?: "?").append(' ').append(transaction.target ?: "?").append('\n')
        append("time: ").append(PcapFormat.dateTime(transaction.timestampMs)).append('\n')
        append("client: ").append(transaction.clientAddress).append(':')
            .append(transaction.clientPort).append('\n')
        append("server: ").append(transaction.serverAddress).append(':')
            .append(transaction.serverPort).append('\n')
        append("stream: #").append(transaction.streamId).append('\n')

        transaction.statusCode?.let { status -> append("status: ").append(status).append('\n') }
        transaction.contentType?.let { type -> append("content-type: ").append(type).append('\n') }

        append("request: ").append(PcapFormat.bytes(transaction.requestBytes)).append('\n')
        append("response: ").append(PcapFormat.bytes(transaction.responseBytes)).append('\n')

        if (transaction.requestHeaders.isNotEmpty()) {
            append("\nrequest headers:\n")

            transaction.requestHeaders.forEach { (key, value) ->
                append(key).append(": ").append(value).append('\n')
            }
        }

        if (transaction.responseHeaders.isNotEmpty()) {
            append("\nresponse headers:\n")

            transaction.responseHeaders.forEach { (key, value) ->
                append(key).append(": ").append(value).append('\n')
            }
        }
    }.trimEnd()

    private fun describeStream(stream: PcapTcpStream): CharSequence = buildString {
        append("client: ").append(stream.client.address).append(':')
            .append(stream.client.port).append('\n')
        append("server: ").append(stream.server.address).append(':')
            .append(stream.server.port).append('\n')
        append("packets: ").append(stream.packets).append('\n')
        append("bytes: ").append(PcapFormat.bytes(stream.bytes)).append('\n')
        append("first: ").append(PcapFormat.dateTime(stream.firstTimestampMs)).append('\n')
        append("last: ").append(PcapFormat.dateTime(stream.lastTimestampMs)).append('\n')

        val flags = buildList {
            if (stream.syn) add("SYN")
            if (stream.fin) add("FIN")
            if (stream.rst) add("RST")
        }

        append("flags: ").append(if (flags.isEmpty()) "-" else flags.joinToString(" ")).append('\n')
        append("http: ").append(if (stream.http) "yes" else "no").append('\n')

        if (stream.gaps > 0) append("gaps: ").append(stream.gaps).append('\n')
    }.trimEnd()
}
