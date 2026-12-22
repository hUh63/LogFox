package com.f0x1d.logfox.feature.logging.presentation.list.viewholder

import android.view.Gravity
import androidx.appcompat.widget.PopupMenu
import com.f0x1d.logfox.core.recycler.viewholder.BaseViewHolder
import com.f0x1d.logfox.feature.logging.presentation.R
import com.f0x1d.logfox.feature.logging.presentation.databinding.ItemLogBinding
import com.f0x1d.logfox.feature.logging.presentation.list.model.LogLineItem

class LogViewHolder(
    binding: ItemLogBinding,
    private val onClick: (LogLineItem) -> Unit,
    private val onSelectClick: (LogLineItem) -> Unit,
    private val onCopyClick: (LogLineItem) -> Unit,
    private val onShareClick: (LogLineItem) -> Unit,
    private val onCreateFilterClick: (LogLineItem) -> Unit,
    private val onAddNoteClick: (LogLineItem) -> Unit,
    private val onOnlyTagClick: (LogLineItem) -> Unit,
    private val onOnlyPidClick: (LogLineItem) -> Unit,
    private val onOnlyPackageClick: (LogLineItem) -> Unit,
) : BaseViewHolder<LogLineItem, ItemLogBinding>(binding) {

    /**
     * Built on the first long press.
     *
     * Inflating the menu (and its icons) in the constructor ran on the UI thread for every row
     * that scrolled into view, while the vast majority of rows are never long-pressed.
     */
    private var popupMenu: PopupMenu? = null

    /**
     * The row the open menu belongs to.
     *
     * Resolved from `currentItem` when the menu opens, not when an entry is tapped: the list
     * keeps appending and evicting rows while a menu is on screen, so the adapter position the
     * holder had at the tap is long gone by the time the user picks something - the entry either
     * acted on another row or on nothing at all.
     *
     * It is deliberately *not* cleared in [bindTo]: a rebind of the same holder while the menu is
     * open (the list does that on every tick) would empty it and the tap would do nothing. It is
     * cleared when the menu goes away and when the holder is detached from its view.
     */
    private var menuItem: LogLineItem? = null

    private fun obtainPopupMenu(): PopupMenu = popupMenu ?: PopupMenu(
        binding.root.context,
        binding.root,
        Gravity.END,
    ).apply {
        inflate(R.menu.log_menu)
        setForceShowIcon(true)

        setOnDismissListener { menuItem = null }

        setOnMenuItemClickListener {
            val item = menuItem ?: return@setOnMenuItemClickListener false

            when (it.itemId) {
                R.id.select_item -> {
                    onSelectClick(item)
                    true
                }

                R.id.copy_item -> {
                    onCopyClick(item)
                    true
                }

                // The text-only share of one row: the whole-range entries live in the overflow
                // menu, this is the same thing for the line under the finger
                R.id.share_line_item -> {
                    onShareClick(item)
                    true
                }

                R.id.add_note_item -> {
                    onAddNoteClick(item)
                    true
                }

                R.id.create_filter_item -> {
                    onCreateFilterClick(item)
                    true
                }

                // "Only this tag / PID / package": a one-tap quick filter on this very line
                R.id.only_tag_item -> {
                    onOnlyTagClick(item)
                    true
                }

                R.id.only_pid_item -> {
                    onOnlyPidClick(item)
                    true
                }

                R.id.only_package_item -> {
                    onOnlyPackageClick(item)
                    true
                }

                else -> false
            }
        }
    }.also { popupMenu = it }

    init {
        binding.apply {
            root.setOnClickListener {
                val item = currentItem ?: return@setOnClickListener
                onClick(item)
            }
            root.setOnLongClickListener {
                // Resolved here, at the moment the row is pressed: this is the row the user means,
                // whatever the list does while the menu is showing
                menuItem = currentItem

                obtainPopupMenu().show()
                return@setOnLongClickListener true
            }
        }
    }

    /**
     * Text size last applied, in the same unit [bindTo] receives it (sp).
     *
     * `TextView.setTextSize` re-runs the layout pass even when the value did not change, and a
     * scrolling list rebinds a row on every frame - so the size is only pushed when it actually
     * differs. Comparing [ItemLogBinding.logText]'s `textSize` (px) against the item (sp) would
     * never be equal, hence the tracked value.
     */
    private var appliedTextSize: Float = -1f

    /**
     * Rendered text last applied, compared by identity.
     *
     * Every tick evicts the same number of rows as it appends once the buffer is full, so a
     * rebind of a row that did not change anything is the rule, not the exception - and
     * `setText` with the same (Spannable) text re-runs the whole text layout. The mapper reuses
     * the very same item instance for unchanged rows and `copy()` keeps the same text instance
     * for a selection change, so identity is the comparison that answers "did the text change".
     */
    private var appliedText: CharSequence? = null

    /** Expansion last applied (`maxLines` is re-applied because `setText` resets nothing else). */
    private var appliedExpanded: Boolean? = null

    override fun ItemLogBinding.bindTo(data: LogLineItem) {
        if (appliedTextSize != data.textSize) {
            appliedTextSize = data.textSize

            logText.textSize = data.textSize
            levelView.textSize = data.textSize
        }

        if (appliedText !== data.displayText) {
            appliedText = data.displayText

            logText.text = data.displayText
        }

        // The level view is idempotent internally (it compares the level it painted)
        levelView.logLevel = data.level

        if (appliedExpanded != data.expanded) {
            appliedExpanded = data.expanded

            logText.maxLines = if (data.expanded) Int.MAX_VALUE else 1
        }

        if (container.isSelected != data.selected) {
            container.isSelected = data.selected
        }
    }

    override fun ItemLogBinding.detach() {
        menuItem = null
        popupMenu?.dismiss()
    }
}
