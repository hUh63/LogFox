package com.f0x1d.logfox.feature.dataviewer.api.model

/**
 * A SharedPreferences file (`shared_prefs/<name>.xml`) of this app or of another app pulled
 * into our cache directory, see [DatabaseFile.path].
 */
data class SharedPreferencesFile(
    val name: String,
    val path: String,
    val sizeBytes: Long,
)
