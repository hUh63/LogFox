package com.f0x1d.logfox.dex

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemDexEntryBinding

/**
 * Renders [DexEntryRow]s for every list of the DEX browser.
 *
 * The row count is already capped by the screen (a few hundred), so a plain
 * [notifyDataSetChanged] is cheaper than a diff: the lists are replaced wholesale on every
 * keystroke and diffing a 300 row list to find that all of it changed costs more than rebinding
 * the visible rows.
 */
class DexEntryAdapter(
    private val onClick: (DexEntryRow) -> Unit,
) : RecyclerView.Adapter<DexEntryAdapter.Holder>() {

    private val rows = ArrayList<DexEntryRow>()

    fun submitRows(newRows: List<DexEntryRow>) {
        rows.clear()
        rows.addAll(newRows)

        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemDexEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = rows[position]

        holder.binding.dexEntryTitle.text = row.title
        holder.binding.dexEntrySubtitle.text = row.subtitle
        holder.binding.dexEntrySubtitle.isVisible = row.subtitle.isNotEmpty()

        holder.binding.root.setOnClickListener { onClick(row) }
    }

    class Holder(val binding: ItemDexEntryBinding) : RecyclerView.ViewHolder(binding.root)
}
