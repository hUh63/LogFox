package com.f0x1d.logfox.uiinspect

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemUiNodeBinding
import com.f0x1d.logfox.feature.strings.Strings

/**
 * The dumped hierarchy as a list: every row is indented by its depth, so the tree shape stays
 * readable without a real tree view (an ExpandableListView / a nested RecyclerView would have
 * to rebuild the parent relations the parser already flattened away).
 */
class UiNodeAdapter(
    private val onClick: (UiNode) -> Unit,
) : RecyclerView.Adapter<UiNodeAdapter.Holder>() {

    private companion object {
        const val BASE_INDENT_DP = 12

        /** One level of the tree is 12dp of left padding. */
        const val INDENT_STEP_DP = 12

        /**
         * A pathological screen can be 40 containers deep; past this the row would have no room
         * left for its text, and the depth is still readable in the details dialog.
         */
        const val MAX_INDENT_DEPTH = 16
    }

    private var nodes: List<UiNode> = emptyList()

    init {
        setHasStableIds(true)
    }

    fun submit(newNodes: List<UiNode>) {
        // A dump replaces the whole tree, and the ids are stable, so a full refresh is what the
        // list really does - DiffUtil would walk 1000 nodes to report "everything changed"
        if (nodes.size == newNodes.size) {
            var same = true

            for (index in nodes.indices) {
                if (nodes[index] !== newNodes[index]) {
                    same = false

                    break
                }
            }

            if (same) return
        }

        nodes = newNodes
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = nodes.size

    override fun getItemId(position: Int): Long = nodes[position].id.toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val inflater = LayoutInflater.from(parent.context)
        return Holder(ItemUiNodeBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val node = nodes[position]
        val context = holder.itemBinding.root.context

        val density = context.resources.displayMetrics.density
        val depth = node.depth.coerceIn(0, MAX_INDENT_DEPTH)
        val start = ((BASE_INDENT_DP + depth * INDENT_STEP_DP) * density).toInt()

        // updatePaddingRelative() calls requestLayout() even when the padding does not change,
        // and a recycled row is indented to the depth of whatever node lands in it: only touch
        // the padding when the indent really moved
        if (holder.appliedIndent != start) {
            holder.appliedIndent = start

            holder.itemBinding.nodeRow.updatePaddingRelative(start = start)
        }

        holder.itemBinding.nodeClass.text =
            node.simpleClassName.ifEmpty { context.getString(Strings.ui_inspect_unknown_node) }

        val flags = node.flagsText
        holder.itemBinding.nodeFlags.isVisible = flags.isNotEmpty()
        holder.itemBinding.nodeFlags.text = flags

        val id = node.resourceIdName
        holder.itemBinding.nodeId.isVisible = id.isNotEmpty()
        holder.itemBinding.nodeId.text = if (id.isEmpty()) "" else "@$id"

        val label = node.text.ifBlank { node.contentDesc }.trim()
        holder.itemBinding.nodeText.isVisible = label.isNotEmpty()
        holder.itemBinding.nodeText.text = label

        holder.itemBinding.nodeRow.setOnClickListener { onClick(node) }
    }

    class Holder(val itemBinding: ItemUiNodeBinding) : RecyclerView.ViewHolder(itemBinding.root) {

        /** The start padding this row currently carries, so an unchanged indent skips a relayout. */
        var appliedIndent: Int = -1
    }
}
