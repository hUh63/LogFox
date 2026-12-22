package com.f0x1d.logfox.activitychain

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemActivityChainHopBinding
import com.f0x1d.logfox.feature.strings.Strings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The chain of one package: one row per recognised launch, oldest first.
 *
 * An activity of the package itself is rendered as its short class name in bold; an activity of
 * another package (a browser opened from the app, a share target, ...) keeps its full name in
 * italics, so a cross-package launch is visible at a glance instead of looking like a screen of
 * the app that was tracked.
 */
class ActivityChainHopAdapter :
    ListAdapter<ActivityHop, ActivityChainHopAdapter.HopViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HopViewHolder =
        HopViewHolder(
            ItemActivityChainHopBinding.inflate(LayoutInflater.from(parent.context), parent, false),
        )

    override fun onBindViewHolder(holder: HopViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class HopViewHolder(private val binding: ItemActivityChainHopBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

        private val boldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)

        private val italicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)

        fun bind(hop: ActivityHop) {
            val context = binding.root.context

            binding.hopTime.text = timeFormat.format(Date(hop.timestampMs))

            binding.hopSource.text = buildString {
                append(hop.source.name)

                if (!hop.samePackage) {
                    append(" · ").append(context.getString(Strings.activity_chain_hop_other_package))
                }

                // The error and crash lines the package printed while this activity was on screen.
                // A badge on the source line instead of a second row: the chain is a list of
                // launches, and "which screen was open when it broke" is answered by this one mark
                if (hop.errorCount > 0) {
                    append(" · ").append(
                        context.getString(Strings.activity_chain_hop_errors, hop.errorCount),
                    )
                }

                if (hop.crashCount > 0) {
                    append(" · ").append(
                        context.getString(Strings.activity_chain_hop_crashes, hop.crashCount),
                    )
                }
            }

            binding.hopUid.text = hop.uid?.let { uid ->
                context.getString(Strings.activity_chain_hop_uid, uid)
            }.orEmpty()

            binding.hopActivity.text = if (hop.samePackage) hop.shortName else hop.activity
            binding.hopActivity.typeface = if (hop.samePackage) boldTypeface else italicTypeface

            val from = hop.fromActivity

            binding.hopFrom.isVisible = from != null
            binding.hopFrom.text = if (from == null) {
                ""
            } else {
                context.getString(Strings.activity_chain_hop_from, from.substringAfterLast('.'))
            }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<ActivityHop>() {
            override fun areItemsTheSame(oldItem: ActivityHop, newItem: ActivityHop): Boolean =
                oldItem.timestampMs == newItem.timestampMs && oldItem.activity == newItem.activity

            override fun areContentsTheSame(oldItem: ActivityHop, newItem: ActivityHop): Boolean =
                oldItem == newItem
        }
    }
}
