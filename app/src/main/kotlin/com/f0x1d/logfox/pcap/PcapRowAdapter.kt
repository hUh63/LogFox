package com.f0x1d.logfox.pcap

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemPcapRowBinding
import com.f0x1d.logfox.feature.strings.Strings

/**
 * Renders the rows of an imported capture: a DNS record, an HTTP transaction or a TCP stream.
 *
 * A row is one line of [PcapRow] - the list is rebuilt by the screen whenever the filter changes,
 * and the rows themselves never change, so the diff is on the row identity alone.
 */
class PcapRowAdapter(
    private val onClick: (PcapRow) -> Unit,
) : ListAdapter<PcapRow, PcapRowAdapter.RowViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowViewHolder =
        RowViewHolder(
            ItemPcapRowBinding.inflate(LayoutInflater.from(parent.context), parent, false),
            onClick,
        )

    override fun onBindViewHolder(holder: RowViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class RowViewHolder(
        private val binding: ItemPcapRowBinding,
        private val onClick: (PcapRow) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: PcapRow) {
            val context = binding.root.context

            when (row) {
                is PcapRow.Dns -> {
                    val record = row.record

                    binding.rowTime.text = PcapFormat.time(record.timestampMs)
                    binding.rowKind.text = context.getString(Strings.pcap_kind_dns)

                    binding.rowTitle.text = buildString {
                        append(record.name.ifEmpty { "?" })

                        if (record.typeName.isNotEmpty()) append(' ').append(record.typeName)
                    }

                    binding.rowSubtitle.text = buildString {
                        append(
                            context.getString(
                                if (record.isResponse) {
                                    Strings.pcap_row_dns_answer
                                } else {
                                    Strings.pcap_row_dns_query
                                },
                            ),
                        )

                        append(" · ").append(record.clientAddress).append(':').append(record.clientPort)

                        if (record.isResponse) {
                            append(" · ")

                            append(
                                when {
                                    record.addresses.isNotEmpty() -> record.addresses.joinToString(", ")
                                    record.rcode == 0 -> context.getString(Strings.pcap_row_dns_no_answer)
                                    else -> context.getString(Strings.pcap_row_dns_rcode, record.rcode)
                                },
                            )
                        }
                    }
                }

                is PcapRow.Http -> {
                    val transaction = row.transaction

                    binding.rowTime.text = PcapFormat.time(transaction.timestampMs)
                    binding.rowKind.text = context.getString(Strings.pcap_kind_http)

                    binding.rowTitle.text = buildString {
                        append(transaction.method ?: "?")
                        append(' ')
                        append(transaction.target ?: "?")
                    }

                    binding.rowSubtitle.text = buildString {
                        transaction.host?.let { host -> append(host).append(" · ") }

                        append(transaction.serverAddress).append(':').append(transaction.serverPort)

                        transaction.statusCode?.let { status -> append(" · ").append(status) }

                        transaction.contentType?.let { type -> append(" · ").append(type) }

                        append(" · ↑").append(PcapFormat.bytes(transaction.requestBytes))
                        append(" ↓").append(PcapFormat.bytes(transaction.responseBytes))
                    }
                }

                is PcapRow.Stream -> {
                    val stream = row.stream

                    binding.rowTime.text = PcapFormat.time(stream.firstTimestampMs)
                    binding.rowKind.text = context.getString(Strings.pcap_kind_tcp)

                    binding.rowTitle.text = buildString {
                        append(stream.client.address).append(':').append(stream.client.port)
                        append(" → ")
                        append(stream.server.address).append(':').append(stream.server.port)
                    }

                    binding.rowSubtitle.text = buildString {
                        append(
                            context.getString(
                                Strings.pcap_row_stream,
                                stream.packets,
                                PcapFormat.bytes(stream.bytes),
                            ),
                        )

                        if (stream.http) append(" · HTTP")
                        if (stream.gaps > 0) append(" · gaps ").append(stream.gaps)
                    }
                }
            }

            binding.root.setOnClickListener { onClick(row) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<PcapRow>() {
            override fun areItemsTheSame(oldItem: PcapRow, newItem: PcapRow): Boolean =
                oldItem.key() == newItem.key()

            override fun areContentsTheSame(oldItem: PcapRow, newItem: PcapRow): Boolean =
                oldItem == newItem

            private fun PcapRow.key(): String = when (this) {
                is PcapRow.Dns -> "dns:${record.timestampMs}:${record.transactionId}:${record.name}"
                is PcapRow.Http -> "http:${transaction.streamId}"
                is PcapRow.Stream -> "tcp:${stream.id}"
            }
        }
    }
}
