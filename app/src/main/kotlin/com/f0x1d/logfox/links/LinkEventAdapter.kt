package com.f0x1d.logfox.links

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemLinkBinding
import com.f0x1d.logfox.feature.strings.Strings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One row per distinct URL: when it was last seen, which host it belongs to, the whole URL and
 * how often it was logged.
 *
 * A tap opens the link in whatever the device uses for the scheme ([LinksActivity] does the
 * launching) and a long press copies it - the URL is stored whole (up to
 * [LinkDetector.MAX_URL_LENGTH]) and the ellipsize of the row is only a rendering decision, so
 * what gets copied or opened is never a truncated one.
 */
class LinkEventAdapter(
    private val onClick: (LinkEvent) -> Unit,
    private val onLongClick: (LinkEvent) -> Unit,
) : ListAdapter<LinkEvent, LinkEventAdapter.EventViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EventViewHolder =
        EventViewHolder(
            binding = ItemLinkBinding.inflate(LayoutInflater.from(parent.context), parent, false),
            onClick = onClick,
            onLongClick = onLongClick,
        )

    override fun onBindViewHolder(holder: EventViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class EventViewHolder(
        private val binding: ItemLinkBinding,
        private val onClick: (LinkEvent) -> Unit,
        private val onLongClick: (LinkEvent) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        private var current: LinkEvent? = null

        init {
            // A recycled row must never act on the previous event
            binding.root.setOnClickListener { current?.let(onClick) }
            binding.root.setOnLongClickListener {
                current?.let(onLongClick)
                true
            }
        }

        fun bind(event: LinkEvent) {
            current = event

            val context = binding.root.context

            binding.linkTime.text = timeFormat.format(Date(event.lastSeen))
            binding.linkHost.text = event.host
            binding.linkUrl.text = event.url
            binding.linkCount.text = context.getString(Strings.links_count, event.count)

            binding.linkKind.text = context.getString(
                when (event.kind) {
                    LinkKind.MEDIA -> Strings.links_kind_media
                    LinkKind.WEB -> Strings.links_kind_web
                },
            )
        }
    }

    private companion object {
        /**
         * The URL is the identity: a repeat of the same URL updates the count of the existing
         * row instead of adding one, so `areItemsTheSame` comparing the URL is what keeps a row
         * in place while its `count` moves.
         */
        val DIFF = object : DiffUtil.ItemCallback<LinkEvent>() {
            override fun areItemsTheSame(oldItem: LinkEvent, newItem: LinkEvent): Boolean =
                oldItem.url == newItem.url

            override fun areContentsTheSame(oldItem: LinkEvent, newItem: LinkEvent): Boolean =
                oldItem == newItem
        }
    }
}
