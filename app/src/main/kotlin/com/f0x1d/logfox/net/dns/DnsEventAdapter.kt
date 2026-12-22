package com.f0x1d.logfox.net.dns

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemDnsEventBinding
import com.f0x1d.logfox.feature.strings.Strings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders the captured queries: when, what, who asked and what came back.
 *
 * The list is published newest first by [DnsEventStore] and only ever grows at the head and
 * shrinks at the tail, so [submitList] turns an emission into one insert notification and one
 * remove notification.
 *
 * It used to be a `ListAdapter` with a `DiffUtil` item callback: every 250 ms the whole 5000 row
 * list went through `DiffUtil`, which is O(n) but with a data class `equals`, a payload scan per
 * row and an allocation per comparison. At four emissions per second that is the "the list freezes
 * while it is capturing" bug.
 *
 * Rows are found again by [DnsEvent.id], not by instance: an owner that is resolved after the
 * query was recorded (see [DnsEventStore.updateAttribution]) replaces the instance of its row
 * without adding or removing one, and that row - and only that one - has to be rebound. A couple
 * of plain loops over references, no allocation and no `equals` over the whole event (which
 * would compare a list of addresses per row).
 */
class DnsEventAdapter : RecyclerView.Adapter<DnsEventAdapter.EventViewHolder>() {

    private val items = ArrayList<DnsEvent>()

    fun submitList(list: List<DnsEvent>) {
        val oldSize = items.size

        // The rows that are already on screen start at `added` in the new list. `oldSize == 0`
        // is the first emission, which is just the whole list
        val added = if (oldSize == 0) list.size else indexOfId(list, items[0].id)

        // The row that was on screen is gone (the list was cleared, or the ring buffer wrapped
        // past a paused collector). A full refresh is rare and always correct
        if (added < 0) {
            replaceAll(list)

            return
        }

        val kept = minOf(oldSize, list.size - added)

        // Same ids in the same order: anything else means the window moved in a way this
        // incremental path does not describe, so it falls back to a full refresh
        for (index in 0 until kept) {
            if (items[index].id != list[added + index].id) {
                replaceAll(list)

                return
            }
        }

        val removed = oldSize - kept

        if (added > 0) items.addAll(0, list.subList(0, added))

        if (removed > 0) items.subList(added + kept, items.size).clear()

        if (added > 0) notifyItemRangeInserted(0, added)

        if (removed > 0) notifyItemRangeRemoved(added + kept, removed)

        // In-place changes: the owner of a row arrived after the row was shown. The instance
        // differs, the id does not - take the new one over and rebind exactly those rows. The
        // new instance has to be stored here: binding reads `items`, so keeping the old one
        // would rebind the same stale row again on every tick
        for (index in 0 until kept) {
            if (items[added + index] !== list[added + index]) {
                items[added + index] = list[added + index]

                notifyItemChanged(added + index)
            }
        }
    }

    /** Where [id] sits in [list], or -1. An id is unique, so the first match is the only one. */
    private fun indexOfId(list: List<DnsEvent>, id: Long): Int {
        for (index in list.indices) {
            if (list[index].id == id) return index
        }

        return -1
    }

    private fun replaceAll(list: List<DnsEvent>) {
        items.clear()
        items.addAll(list)

        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EventViewHolder =
        EventViewHolder(ItemDnsEventBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: EventViewHolder, position: Int) {
        holder.bind(items[position])
    }

    class EventViewHolder(private val binding: ItemDnsEventBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(event: DnsEvent) {
            val context = binding.root.context

            binding.eventTime.text = formatEventTime(event.timestamp)

            binding.eventWatched.isVisible = event.watched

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
}

/**
 * One `HH:mm:ss.SSS` formatter per thread instead of one per view holder.
 *
 * A holder is created per visible row, and a `SimpleDateFormat` carries its own calendar and
 * locale data: every row that was bound allocated one.
 */
private object EventTimeFormat {

    private val formatters: ThreadLocal<SimpleDateFormat> = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    }

    fun format(timestamp: Long): String {
        val formatter: SimpleDateFormat = formatters.get()!!

        return formatter.format(Date(timestamp))
    }
}

private fun formatEventTime(timestamp: Long): String = EventTimeFormat.format(timestamp)
