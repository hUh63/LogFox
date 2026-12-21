package com.f0x1d.logfox.feature.dataviewer.api.model

/**
 * A SQLite database file that can be opened by the viewer.
 *
 * [path] is the absolute path of the file that is actually read: for a database of this app it
 * points into `/data/data/<package>/databases`, for a file of another app it points into the
 * copy that was pulled into our cache directory.
 */
data class DatabaseFile(
    val name: String,
    val path: String,
    val sizeBytes: Long,
)
