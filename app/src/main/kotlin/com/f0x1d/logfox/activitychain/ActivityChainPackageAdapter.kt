package com.f0x1d.logfox.activitychain

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemActivityChainPackageBinding
import com.f0x1d.logfox.feature.strings.Strings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The first screen of the feature: one row per package that has a chain, most recent first.
 *
 * The rows come straight from [ActivityChainStore.packages] and are immutable, so the adapter
 * only has to diff what it is given.
 */
class ActivityChainPackageAdapter(
    private val onClick: (ActivityChainPackageSummary) -> Unit,
) : ListAdapter<ActivityChainPackageSummary, ActivityChainPackageAdapter.PackageViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PackageViewHolder =
        PackageViewHolder(
            ItemActivityChainPackageBinding.inflate(LayoutInflater.from(parent.context), parent, false),
            onClick,
        )

    override fun onBindViewHolder(holder: PackageViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class PackageViewHolder(
        private val binding: ItemActivityChainPackageBinding,
        private val onClick: (ActivityChainPackageSummary) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        fun bind(summary: ActivityChainPackageSummary) {
            val context = binding.root.context

            binding.chainPackageName.text = summary.packageName
            binding.chainPackageSteps.text =
                context.getString(Strings.activity_chain_package_steps, summary.steps)
            binding.chainPackageLast.text = context.getString(
                Strings.activity_chain_package_last,
                timeFormat.format(Date(summary.lastTimestampMs)),
                summary.lastActivityShort,
            )

            binding.root.setOnClickListener { onClick(summary) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<ActivityChainPackageSummary>() {
            override fun areItemsTheSame(
                oldItem: ActivityChainPackageSummary,
                newItem: ActivityChainPackageSummary,
            ): Boolean = oldItem.packageName == newItem.packageName

            override fun areContentsTheSame(
                oldItem: ActivityChainPackageSummary,
                newItem: ActivityChainPackageSummary,
            ): Boolean = oldItem == newItem
        }
    }
}
