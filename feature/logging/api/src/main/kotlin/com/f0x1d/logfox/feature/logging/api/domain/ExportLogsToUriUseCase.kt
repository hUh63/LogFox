package com.f0x1d.logfox.feature.logging.api.domain

import android.net.Uri
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsOptions
import com.f0x1d.logfox.feature.logging.api.model.ExportLogsResult
import com.f0x1d.logfox.feature.logging.api.model.LogLine

interface ExportLogsToUriUseCase {
    /**
     * Writes [lines] to [uri].
     *
     * The document is streamed: only one formatted line is alive at a time, so a 200 000 line
     * dump never becomes one huge String in memory.
     *
     * @param options format and whether the device info block is written
     * @param deviceInfo device snapshot rows ([Pair] of label to value) collected by the caller;
     *   ignored unless [ExportLogsOptions.includeDeviceInfo] is set. The use case lives in a
     *   module without a Context, so collecting the snapshot stays with the caller.
     * @return how many lines and bytes were written
     *
     * @throws java.io.IOException when the URI cannot be opened or the write fails
     */
    suspend operator fun invoke(
        lines: List<LogLine>,
        uri: Uri,
        options: ExportLogsOptions = ExportLogsOptions(),
        deviceInfo: List<Pair<String, String>> = emptyList(),
    ): ExportLogsResult
}
