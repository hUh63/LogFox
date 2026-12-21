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

    private fun obtainPopupMenu(): PopupMenu = popupMenu ?: PopupMenu(
        binding.root.context,
        binding.root,
        Gravity.END,
    ).apply {
        inflate(R.menu.log_menu)
        setForceShowIcon(true)

        setOnMenuItemClickListener {
            val item = currentItem ?: return@setOnMenuItemClickListener false

            when (it.itemId) {
                R.id.select_item -> {
                    onSelectClick(item)
                    true
                }

                R.id.copy_item -> {
                    onCopyClick(item)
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

    override fun ItemLogBinding.bindTo(data: LogLineItem) {
        if (appliedTextSize != data.textSize) {
            appliedTextSize = data.textSize

            logText.textSize = data.textSize
            levelView.textSize = data.textSize
        }

        logText.text = data.displayText

        levelView.logLevel = data.level

        logText.maxLines = if (data.expanded) Int.MAX_VALUE else 1
        container.isSelected = data.selected
    }

    override fun ItemLogBinding.detach() {
        popupMenu?.dismiss()
    }
}
