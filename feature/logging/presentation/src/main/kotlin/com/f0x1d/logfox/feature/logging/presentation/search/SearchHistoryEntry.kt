package com.f0x1d.logfox.feature.logging.presentation.search

import com.f0x1d.logfox.feature.logging.api.model.LogSearchMode

/**
 * One entry of the search history: the query that was applied and the mode it was applied in.
 *
 * Both are stored because they are both part of "the search the user ran": the same text in
 * `NORMAL` and in `REGEX` matches completely different lines, and picking a chip has to bring
 * back the mode it was saved with - the panel shows the mode as a `-` / `re:` prefix of the chip.
 */
internal data class SearchHistoryEntry(
    val query: String,
    val mode: LogSearchMode = LogSearchMode.NORMAL,
)
