package com.f0x1d.logfox.feature.dataviewer.presentation

import com.f0x1d.logfox.core.recycler.Identifiable

/**
 * One row of the list. [id] is what comes back in
 * [com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerCommand.ItemClicked], so it holds
 * the value the reducer needs: a path for a file, a name for a table or a line of a row.
 *
 * [title] is empty for the rows of the root screen, their labels are resolved by the view holder
 * from [id] (the mapper runs off the main thread and has no resources).
 */
internal data class DataViewerRow(
    override val id: String,
    val title: String,
    val subtitle: String?,
) : Identifiable
