package com.f0x1d.logfox.feature.dataviewer.api.model

/**
 * One page of a table.
 *
 * Values are already rendered to text: `NULL` for a null cell, `<blob N bytes>` for a blob and
 * an ellipsis-terminated prefix for values that are too long to be shown.
 */
data class DatabaseTablePage(
    val columns: List<String>,
    val rows: List<List<String>>,
    val hasMore: Boolean,
)
