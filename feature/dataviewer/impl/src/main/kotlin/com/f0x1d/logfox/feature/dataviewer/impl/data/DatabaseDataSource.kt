package com.f0x1d.logfox.feature.dataviewer.impl.data

import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import java.io.File

internal interface DatabaseDataSource {

    fun localDatabases(): List<DatabaseFile>

    /**
     * Copies the database together with its `-wal` and `-shm` companions into our cache and
     * returns the copy.
     *
     * Reading the database of this app directly is not safe: it is opened in WAL mode and being
     * written to by the app itself, so a read-only handle on the original file either misses the
     * un-checkpointed part of the data or fails to open at all (`-shm` needs write access).
     */
    /**
     * Runs [block] on the cached copy of [databasePath] while holding a read lease: the copy
     * cannot be replaced until [block] returns. Used by exports that stream the file directly
     * instead of opening a SQLite handle.
     */
    fun <T> withCopyForRead(databasePath: String, block: (File) -> T): T

    suspend fun tables(databasePath: String): List<String>

    suspend fun page(databasePath: String, table: String, offset: Int, limit: Int): DatabaseTablePage
}
