package com.f0x1d.logfox.feature.crashes.api.data

import android.net.Uri

/**
 * Stores an imported ProGuard/R8 mapping.txt and retraces obfuscated stack traces with it
 * (F0x1d/LogFox#264).
 */
interface CrashesRetraceRepository {

    fun isMappingAvailable(): Boolean

    /** Parses and stores the file, reporting why it was rejected when that happens. */
    suspend fun importMapping(uri: Uri): MappingImportResult

    suspend fun clearMapping()

    fun retrace(text: String): String
}
