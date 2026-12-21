package com.f0x1d.logfox.sensitive

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemSensitiveEventBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One row per recognised value: what kind it is, the (ellipsized) value, the short note and
 * where it came from. Tapping a row opens the detail sheet in [SensitiveActivity]; the row
 * itself never truncates the stored value - the ellipsize is a rendering decision and the
 * adapter hands the whole (already capped) value to the detail sheet.
 */
class SensitiveEventAdapter(
    private val onClick: (SensitiveEvent) -> Unit,
) : ListAdapter<SensitiveEvent, SensitiveEventAdapter.EventViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EventViewHolder =
        EventViewHolder(
            binding = ItemSensitiveEventBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            ),
            onClick = onClick,
        )

    override fun onBindViewHolder(holder: EventViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class EventViewHolder(
        private val binding: ItemSensitiveEventBinding,
        private val onClick: (SensitiveEvent) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

        private var current: SensitiveEvent? = null

        init {
            // A recycled row must never keep the previous event
            binding.root.setOnClickListener { current?.let(onClick) }
        }

        fun bind(event: SensitiveEvent) {
            current = event

            val context = binding.root.context

            binding.sensItemKind.text = context.getString(event.kind.labelRes)
            binding.sensItemTime.text = timeFormat.format(Date(event.timestamp))
            binding.sensItemValue.text = event.value
            binding.sensItemDescription.text = event.description
            binding.sensItemSource.text = buildString {
                append(event.sourceTag)

                event.packageName?.takeIf { it.isNotEmpty() }?.let { packageName ->
                    append(" · ").append(packageName)
                }
            }
        }
    }

    private companion object {
        /**
         * Ids come from one process-wide counter, so a row keeps its identity while the list
         * grows and the whole list only re-diffs when something was really added or cleared.
         */
        val DIFF = object : DiffUtil.ItemCallback<SensitiveEvent>() {
            override fun areItemsTheSame(oldItem: SensitiveEvent, newItem: SensitiveEvent): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: SensitiveEvent, newItem: SensitiveEvent): Boolean =
                oldItem == newItem
        }
    }
}
