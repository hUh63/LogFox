package com.f0x1d.logfox.net.dns

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemDnsEventBinding
import com.f0x1d.logfox.feature.strings.Strings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders the captured queries: when, what, who asked and what came back.
 *
 * The list itself is owned by [DnsEventStore] and is already immutable, so the adapter only has
 * to diff what it is given.
 */
class DnsEventAdapter : ListAdapter<DnsEvent, DnsEventAdapter.EventViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EventViewHolder =
        EventViewHolder(ItemDnsEventBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: EventViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class EventViewHolder(private val binding: ItemDnsEventBinding) : RecyclerView.ViewHolder(binding.root) {

        private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

        fun bind(event: DnsEvent) {
            val context = binding.root.context

            binding.eventTime.text = timeFormat.format(Date(event.timestamp))

            binding.eventCategory.text = buildString {
                append(context.getString(categoryLabel(event.category)))

                event.vendor?.let { vendor -> append(" / ").append(vendor) }
            }

            binding.eventQname.text = event.qname

            binding.eventIps.text = when {
                event.ips.isNotEmpty() -> event.ips.joinToString(", ")
                event.rcode != DnsCodec.RCODE_NOERROR ->
                    context.getString(Strings.dns_capture_rcode, event.rcode)
                else -> context.getString(Strings.dns_capture_no_answer)
            }

            binding.eventApp.text = when {
                event.packageName != null -> "${event.packageName} (${event.uid})"
                event.uid >= 0 -> context.getString(Strings.dns_capture_uid_only, event.uid)
                else -> context.getString(Strings.dns_capture_unknown_app)
            }

            binding.eventElapsed.text = context.getString(Strings.dns_capture_elapsed, event.elapsedMs)
        }

        private fun categoryLabel(category: DnsCategory): Int = when (category) {
            DnsCategory.AD -> Strings.dns_capture_category_ad
            DnsCategory.TRACKER -> Strings.dns_capture_category_tracker
            DnsCategory.VIDEO -> Strings.dns_capture_category_video
            DnsCategory.NORMAL -> Strings.dns_capture_category_normal
        }
    }

    private companion object {
        /**
         * Two identical names in the same millisecond are indistinguishable anyway, and the list
         * is only ever appended to or cleared, so this is a stable identity for a diff.
         */
        val DIFF = object : DiffUtil.ItemCallback<DnsEvent>() {
            override fun areItemsTheSame(oldItem: DnsEvent, newItem: DnsEvent): Boolean =
                oldItem.timestamp == newItem.timestamp &&
                    oldItem.qname == newItem.qname &&
                    oldItem.qtype == newItem.qtype

            override fun areContentsTheSame(oldItem: DnsEvent, newItem: DnsEvent): Boolean =
                oldItem == newItem
        }
    }
}
