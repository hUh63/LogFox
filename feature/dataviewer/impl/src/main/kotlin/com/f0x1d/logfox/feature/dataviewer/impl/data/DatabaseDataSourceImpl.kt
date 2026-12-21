package com.f0x1d.logfox.feature.dataviewer.impl.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseFile
import com.f0x1d.logfox.feature.dataviewer.api.model.DatabaseTablePage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject

internal class DatabaseDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : DatabaseDataSource {

    private companion object {
        const val COPY_DIRECTORY = "dataviewer/databases"

        const val NULL_VALUE = "NULL"

        const val MAX_CELL_CHARS = 200

        const val TABLES_QUERY =
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"

        val COMPANION_SUFFIXES = listOf("-wal", "-shm", "-journal")
    }

    /**
     * The copy taken from one database, with the read-only handle opened on it.
     *
     * [signature] identifies the state of the *source* files the copy was made from; as long as
     * it does not change the copy and the handle on it stay valid.
     */
    private class CachedCopy(val signature: String, val file: File) {
        var database: SQLiteDatabase? = null

        fun close() {
            runCatching { database?.close() }

            database = null
        }
    }

    /**
     * Guards [cachedCopy] and its files: one database is copied, opened and read under this
     * lock, so a second caller cannot delete the directory a first one is still reading from.
     */
    private val lock = Any()

    @Volatile
    private var cachedCopy: CachedCopy? = null

    override fun localDatabases(): List<DatabaseFile> = context.databaseList()
        .filterNot { name -> COMPANION_SUFFIXES.any { suffix -> name.endsWith(suffix) } }
        .map { name ->
            val file = context.getDatabasePath(name)

            DatabaseFile(
                name = name,
                path = file.absolutePath,
                sizeBytes = if (file.exists()) file.length() else 0L,
            )
        }
        .sortedBy(DatabaseFile::name)

    /**
     * The copy of [databasePath] to read from, re-made only when the source changed.
     *
     * Every call used to delete the cached directory and copy the whole database again: opening
     * a table copied the file for the list of tables and once more for each page, so paging was
     * O(size of the database) per page, and two concurrent readers could delete the copy the
     * other one was still reading. The cache key is the size and mtime of the database and of
     * its `-wal`/`-shm`/`-journal` companions, so a checkpoint or a new WAL frame still forces a
     * fresh copy.
     */
    override fun copyForRead(databasePath: String): File = synchronized(lock) {
        freshCopy(databasePath).file
    }

    override suspend fun tables(databasePath: String): List<String> = withContext(ioDispatcher) {
        withDatabase(databasePath) { database ->
            val tables = mutableListOf<String>()

            database.rawQuery(TABLES_QUERY, null).use { cursor ->
                while (cursor.moveToNext()) {
                    tables.add(cursor.getString(0) ?: "")
                }
            }

            tables
        }
    }

    override suspend fun page(
        databasePath: String,
        table: String,
        offset: Int,
        limit: Int,
    ): DatabaseTablePage = withContext(ioDispatcher) {
        withDatabase(databasePath) { database ->
            // One row more than requested tells whether the next page exists without a second
            // (expensive) COUNT(*) query over the whole table
            val tableName = table.replace("\"", "\"\"")
            val query = "SELECT * FROM \"$tableName\" LIMIT ${limit + 1} OFFSET $offset"

            database.rawQuery(query, null).use { cursor ->
                val columns = (0 until cursor.columnCount).map { index -> cursor.getColumnName(index) }
                val rows = mutableListOf<List<String>>()

                while (cursor.moveToNext()) {
                    rows.add((0 until cursor.columnCount).map { index -> cellValue(cursor, index) })
                }

                val hasMore = rows.size > limit
                if (hasMore) rows.removeAt(rows.size - 1)

                DatabaseTablePage(
                    columns = columns,
                    rows = rows,
                    hasMore = hasMore,
                )
            }
        }
    }

    private fun <T> withDatabase(databasePath: String, block: (SQLiteDatabase) -> T): T = synchronized(lock) {
        val copy = freshCopy(databasePath)

        // The copy and its handle are reused as long as the source did not change: opening the
        // database (and parsing its schema) was paid once per page before
        val database = copy.database?.takeIf { it.isOpen }
            ?: openReadOnly(copy.file).also { copy.database = it }

        block(database)
    }

    private fun openReadOnly(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
        file.absolutePath,
        null,
        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
    )

    /** The cached copy for [databasePath], replaced when the source files changed. */
    private fun freshCopy(databasePath: String): CachedCopy = synchronized(lock) {
        val signature = signatureOf(databasePath)
        val current = cachedCopy

        if (current != null && current.signature == signature && current.file.exists()) {
            current
        } else {
            // The handle of the old copy must be closed before its files are replaced: it would
            // otherwise keep reading the deleted inode (stale rows) instead of the new copy
            current?.close()
            cachedCopy = null

            CachedCopy(signature, copyLocked(databasePath)).also { cachedCopy = it }
        }
    }

    /** Copies the database and its companions. Runs with [lock] held. */
    private fun copyLocked(databasePath: String): File {
        val source = File(databasePath)

        val directory = File(File(context.cacheDir, COPY_DIRECTORY), directoryName(databasePath))

        // A copy made from an older state of the file must never be reused: it would show rows
        // that are long gone (the WAL next to it even more so)
        directory.deleteRecursively()
        directory.mkdirs()

        val target = File(directory, source.name)
        source.copyTo(target = target, overwrite = true)

        COMPANION_SUFFIXES.forEach { suffix ->
            val companion = File(databasePath + suffix)

            if (companion.exists()) {
                companion.copyTo(target = File(target.absolutePath + suffix), overwrite = true)
            }
        }

        return target
    }

    /**
     * Size and mtime of the database plus its companions: the key the cached copy is matched
     * against. A missing database fails here, before anything is copied.
     */
    private fun signatureOf(databasePath: String): String {
        val source = File(databasePath)

        if (!source.exists()) throw FileNotFoundException("database not found: $databasePath")

        val builder = StringBuilder(databasePath)

        (listOf("") + COMPANION_SUFFIXES).forEach { suffix ->
            val file = if (suffix.isEmpty()) source else File(databasePath + suffix)

            builder.append('|')

            if (file.exists()) {
                builder.append(file.length()).append(':').append(file.lastModified())
            } else {
                builder.append('-')
            }
        }

        return builder.toString()
    }

    private fun cellValue(cursor: Cursor, index: Int): String = when (cursor.getType(index)) {
        Cursor.FIELD_TYPE_NULL -> NULL_VALUE

        Cursor.FIELD_TYPE_BLOB -> blobValue(cursor, index)

        else -> truncate(cursor.getString(index) ?: NULL_VALUE)
    }

    /** A blob must not be read into memory just to be displayed, only its size matters here. */
    private fun blobValue(cursor: Cursor, index: Int): String {
        val size = runCatching { cursor.getBlob(index).size }.getOrDefault(0)

        return "<blob $size bytes>"
    }

    private fun truncate(value: String): String =
        if (value.length <= MAX_CELL_CHARS) value else value.take(MAX_CELL_CHARS) + "..."

    private fun directoryName(key: String): String = (key.hashCode().toLong() and 0xFFFFFFFFL).toString(16)
}
