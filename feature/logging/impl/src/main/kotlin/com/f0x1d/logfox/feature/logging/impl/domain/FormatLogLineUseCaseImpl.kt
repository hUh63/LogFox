package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.feature.logging.api.data.LogLineFormatterRepository
import com.f0x1d.logfox.feature.logging.api.domain.FormatLogLineUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import javax.inject.Inject

internal class FormatLogLineUseCaseImpl @Inject constructor(
    private val logLineFormatterRepository: LogLineFormatterRepository,
) : FormatLogLineUseCase {

    /**
     * The line as the list renders it, not as an export would write it: copying a row and
     * sharing a row have to produce the text the user is looking at. "Export in original
     * format" is honoured by the export use case (which goes through `formatForExport`), and
     * nowhere else.
     */
    override fun invoke(
        logLine: LogLine,
    ): String = logLineFormatterRepository.formatOriginal(
        logLine = logLine,
    )

    override fun invoke(lines: List<LogLine>): List<String> =
        logLineFormatterRepository.formatOriginal(lines)

    override fun formatSequence(lines: Sequence<LogLine>): Sequence<String> =
        logLineFormatterRepository.formatOriginalSequence(lines)
}
