package com.f0x1d.logfox.feature.crashes.presentation.common.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.crashes.presentation.databinding.ItemCrashesPagingFooterBinding
import com.f0x1d.logfox.feature.strings.Strings

/**
 * What the bottom of a paged crash list has to say.
 *
 * The lists grow by widening their read window, so the footer is the only place the user sees
 * that there is more: [loading] while the next page is on its way, [hasMore] alone when the next
 * page can be asked for, nothing at all when the window already reached the end.
 */
internal data class CrashesPagingFooter(
    val hasMore: Boolean = false,
    val loading: Boolean = false,
) {

    val visible: Boolean get() = hasMore || loading

    /** True when asking for the next page makes sense right now. */
    val canLoadMore: Boolean get() = hasMore && !loading

    companion object {
        /** Nothing to say: the footer row is not part of the list. */
        val None = CrashesPagingFooter()

        /**
         * Footer for a list that holds [rows] rows.
         *
         * An empty list is either still loading or shows its own placeholder, so it never gets a
         * "load more" row - a paging footer under "no crashes" would contradict the screen.
         */
        fun of(rows: Int, hasMore: Boolean, loading: Boolean): CrashesPagingFooter =
            if (rows > 0) CrashesPagingFooter(hasMore = hasMore, loading = loading) else None
    }
}

/**
 * The paging footer as a list row of its own, combined with the crash rows through a
 * `ConcatAdapter`.
 *
 * It is deliberately a separate adapter: [CrashesAdapter] is a `ListAdapter` whose diff decides
 * what the list re-binds, and the footer is not a crash - keeping it out of that item type means
 * the diffing of the rows is untouched and the footer costs one row at most.
 */
internal class CrashesPagingFooterAdapter(
    private val loadMore: () -> Unit,
) : RecyclerView.Adapter<CrashesPagingFooterAdapter.Holder>() {

    var footer: CrashesPagingFooter = CrashesPagingFooter.None
        private set

    override fun getItemCount(): Int = if (footer.visible) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemCrashesPagingFooterBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(footer, loadMore)

    /**
     * The row appearing/disappearing is an insertion/removal rather than a change, so the
     * RecyclerView measures the list again instead of trying to re-bind a row that is not there.
     * Only the text of an already visible footer is a real change.
     */
    fun submit(newFooter: CrashesPagingFooter) {
        if (newFooter == footer) return

        val wasVisible = footer.visible
        footer = newFooter

        when {
            !wasVisible && newFooter.visible -> notifyItemInserted(FOOTER_POSITION)
            wasVisible && !newFooter.visible -> notifyItemRemoved(FOOTER_POSITION)
            else -> notifyItemChanged(FOOTER_POSITION)
        }
    }

    class Holder(
        private val binding: ItemCrashesPagingFooterBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(footer: CrashesPagingFooter, loadMore: () -> Unit) = with(binding) {
            pagingProgress.isVisible = footer.loading
            pagingText.setText(
                if (footer.loading) Strings.crashes_loading_more else Strings.crashes_load_more,
            )

            // A page that is already on its way cannot be asked for twice; the hint can be
            // tapped when the scroll hint did not fire (a list shorter than the screen)
            if (footer.loading) {
                root.isClickable = false
                root.setOnClickListener(null)
            } else {
                root.isClickable = true
                root.setOnClickListener { loadMore() }
            }
        }
    }

    private companion object {
        const val FOOTER_POSITION = 0
    }
}
