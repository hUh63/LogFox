package com.f0x1d.logfox.feature.dataviewer.impl.data

import com.f0x1d.logfox.feature.dataviewer.api.model.RemoteFiles
import java.io.File

internal interface RemoteFilesDataSource {

    /** Lists the `databases` and `shared_prefs` directories of another app. */
    suspend fun listFiles(packageName: String): RemoteFiles

    /**
     * Copies a file of another app into our cache directory through the selected terminal and
     * returns the local copy.
     */
    suspend fun fetchFile(packageName: String, remotePath: String): File
}
