package com.f0x1d.logfox.feature.dataviewer.api.model

/**
 * A file of another app that was found in its private directory.
 *
 * Only the name is known before the file is pulled: [path] is the remote path inside
 * `/data/data/<package>/`, not a path that can be opened by this app.
 */
data class RemoteFile(
    val name: String,
    val path: String,
)
