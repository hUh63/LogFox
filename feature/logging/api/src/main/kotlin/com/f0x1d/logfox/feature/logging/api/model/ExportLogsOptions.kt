package com.f0x1d.logfox.feature.logging.api.model

/**
 * What the export options dialog picked.
 *
 * Deliberately a small value type: it travels from the dialog through the command, the side
 * effect and the use case, so it must not hold anything the reducer has to interpret.
 *
 * @param format output format, [ExportLogsFormat.TXT] keeps the old behaviour byte for byte
 * @param includeDeviceInfo prepend / attach the permission-free device snapshot
 *   ([com.f0x1d.logfox.feature.crashes.api.diagnosis.DeviceSnapshot]); the entries are
 *   collected by the caller (it owns the Context) and handed to the use case as plain
 *   key/value pairs
 */
data class ExportLogsOptions(
    val format: ExportLogsFormat = ExportLogsFormat.TXT,
    val includeDeviceInfo: Boolean = false,
) {
    companion object {
        val Default = ExportLogsOptions()
    }
}
