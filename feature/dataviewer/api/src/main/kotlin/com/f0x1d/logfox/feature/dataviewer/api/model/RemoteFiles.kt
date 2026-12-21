package com.f0x1d.logfox.feature.dataviewer.api.model

/**
 * What was found in the private directories of another app.
 *
 * Both lists hold remote paths, they have to be pulled into our cache with
 * `FetchRemoteFileUseCase` before they can be read.
 */
data class RemoteFiles(
    val packageName: String,
    val databases: List<RemoteFile>,
    val sharedPreferences: List<RemoteFile>,
)
