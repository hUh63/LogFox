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
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import kotlin.concurrent.withLock

internal class DatabaseDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : DatabaseDataSource {

    private companion object {
        const val COPY_DIRECTORY = "dataviewer/databases"

        const val NULL_VALUE = "NULL"

        const val MAX_CELL_CHARS = 200

        /** Keep a few copies so switching between two databases does not recopy either one. */
        const val MAX_CACHED_COPIES = 3

        /** Rows one page may ask for. A page is rendered into a list, so the limit is bounded. */
        const val MAX_PAGE_ROWS = 200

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

        /** Readers inside a query on [database]; guarded by [lock]. */
        var users = 0

        fun close() {
            runCatching { database?.close() }

            database = null
        }
    }

    /**
     * Guards [cachedCopy] and its files: a copy is made, opened and replaced under this lock, and
     * it is only replaced once the readers of the old one are out of their queries.
     *
     * A [ReentrantLock] rather than `synchronized` because the replacement has to *wait* for those
     * readers with the lock released - a monitor cannot be waited on from inside the block that
     * has to stay exclusive otherwise.
     */
    private val lock = ReentrantLock()

    /** Signalled when the last reader of a copy leaves, so a waiting replacement can go on. */
    private val noReaders = lock.newCondition()

    @Volatile
    private var cachedCopies = LinkedHashMap<String, CachedCopy>(MAX_CACHED_COPIES, 0.75f, true)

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
    override fun <T> withCopyForRead(databasePath: String, block: (File) -> T): T {
        val copy = acquire(databasePath)

        try {
            return block(copy.file)
        } finally {
            release(copy)
        }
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
            // (expensive) COUNT(*) query over the whole table. Both bounds are clamped: a limit
            // came from the caller and a page is rendered into a list, so an unbounded one is a
            // whole table in memory (and a negative offset would be a syntax error, or worse, a
            // full scan)
            val rowsWanted = limit.coerceIn(1, MAX_PAGE_ROWS)
            val from = offset.coerceAtLeast(0)
            val tableName = table.replace("\"", "\"\"")
            val (columns, blobs) = tableColumns(database, tableName)
            val projection = columns.joinToString(", ") { column ->
                val escaped = column.replace("\"", "\"\"")
                // Ask SQLite for the length instead of selecting the blob: getBlob() copies
                // the entire BLOB into the heap just to show "<blob N bytes>".
                if (column in blobs) "length(\"$escaped\") AS \"$escaped\"" else "\"$escaped\""
            }
            val query = "SELECT $projection FROM \"$tableName\" LIMIT ${rowsWanted + 1} OFFSET $from"

            database.rawQuery(query, null).use { cursor ->
                val blobIndices = columns.indices.filter { columns[it] in blobs }.toSet()
                val rows = mutableListOf<List<String>>()

                while (cursor.moveToNext()) {
                    rows.add((0 until cursor.columnCount).map { index ->
                        cellValue(cursor, index, index in blobIndices)
                    })
                }

                val hasMore = rows.size > rowsWanted
                if (hasMore) rows.removeAt(rows.size - 1)

                DatabaseTablePage(
                    columns = columns,
                    rows = rows,
                    hasMore = hasMore,
                )
            }
        }
    }

    /**
     * Runs [block] against the copy of [databasePath].
     *
     * The lock is only held to get (or make) the copy and to open its handle: the query itself
     * runs outside it, so a page and an export - or two pages - no longer wait for each other.
     * The handle is reference counted for that: a copy that has to be replaced while a query is
     * still running on it is only replaced once that query is done (`freshCopyLocked` waits), so
     * no reader ever sees files rewritten under a statement it is reading.
     */
    private fun <T> withDatabase(databasePath: String, block: (SQLiteDatabase) -> T): T {
        val copy = acquire(databasePath)

        try {
            val database = copy.database ?: throw IllegalStateException("no database handle for $databasePath")

            return block(database)
        } finally {
            release(copy)
        }
    }

    /** The copy of [databasePath] with its handle open and a reference held; call [release]. */
    private fun acquire(databasePath: String): CachedCopy = lock.withLock {
        val copy = freshCopyLocked(databasePath)

        // The copy and its handle are reused as long as the source did not change: opening the
        // database (and parsing its schema) was paid once per page before
        if (copy.database?.isOpen != true) copy.database = openReadOnly(copy.file)

        copy.users++

        copy
    }

    private fun release(copy: CachedCopy) {
        lock.withLock {
            copy.users = (copy.users - 1).coerceAtLeast(0)

            if (copy.users == 0) noReaders.signalAll()
        }
    }

    private fun openReadOnly(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
        file.absolutePath,
        null,
        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
    )

    /**
     * The cached copy for [databasePath], replaced when the source files changed. Runs with [lock]
     * held.
     */
    private fun freshCopyLocked(databasePath: String): CachedCopy {
        // Everything is re-read after a wait: another thread may have replaced the copy while this
        // one waited, and the source may have changed again in the meantime
        while (true) {
            val signature = signatureOf(databasePath)
            val current = cachedCopies[databasePath]

            if (current != null && current.signature == signature && current.file.exists()) return current

            if (current != null && current.users > 0) {
                // A reader is inside a query on the copy that is about to be replaced: rewriting
                // its files under it is how a page ends up with rows from two states of the
                // database (or with an I/O error). Waiting for it costs the length of one query
                awaitNoReaders()

                continue
            }

            // The handle of the old copy must be closed before its files are replaced: it would
            // otherwise keep reading the deleted inode (stale rows) instead of the new copy
            current?.close()
            cachedCopies.remove(databasePath)

            // Bound the number of retained copies; never evict a copy that still has a reader.
            val idleVictim = cachedCopies.entries.firstOrNull { it.value.users == 0 }?.key

            if (idleVictim != null && cachedCopies.size >= MAX_CACHED_COPIES) {
                val victim = cachedCopies.remove(idleVictim)
                victim?.close()
                runCatching {
                    File(File(context.cacheDir, COPY_DIRECTORY), directoryName(idleVictim)).deleteRecursively()
                }
                val dirName = directoryName(idleVictim)
                tableSchemas.keys.removeAll { it.contains("/$dirName/") }
            }

            return CachedCopy(signature, copyLocked(databasePath)).also { cachedCopies[databasePath] = it }
        }
    }

    /** Waits for the last reader to leave. Counts as [lock] with the lock released while waiting. */
    private fun awaitNoReaders() {
        try {
            noReaders.await()
        } catch (interruption: InterruptedException) {
            // The caller is being torn down: keep the interrupt visible for whoever comes next
            Thread.currentThread().interrupt()

            throw IllegalStateException(
                "interrupted while waiting for the reader of the database copy",
                interruption,
            )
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

    private data class TableSchema(val columns: List<String>, val blobs: Set<String>)

    private val tableSchemas = java.util.concurrent.ConcurrentHashMap<String, TableSchema>()

    /** Column names and BLOB columns of [tableName], cached per database copy. */
    private fun tableColumns(
        database: SQLiteDatabase,
        tableName: String,
    ): Pair<List<String>, Set<String>> {
        val escaped = tableName.replace("\"", "\"\"")
        val schema = tableSchemas.getOrPut(database.path + "\u0000" + tableName) {
            database.rawQuery("PRAGMA table_info(\"$escaped\")", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                val typeIndex = cursor.getColumnIndex("type")
                val names = mutableListOf<String>()
                val blobs = mutableSetOf<String>()

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIndex) ?: continue
                    names.add(name)
                    if (cursor.getString(typeIndex).orEmpty().contains("BLOB", ignoreCase = true)) {
                        blobs.add(name)
                    }
                }

                TableSchema(names, blobs)
            }
        }

        return schema.columns to schema.blobs
    }

    private fun cellValue(cursor: Cursor, index: Int, blobLengthColumn: Boolean = false): String = when {
        blobLengthColumn -> "<blob ${cursor.getLong(index)} bytes>"
        cursor.getType(index) == Cursor.FIELD_TYPE_NULL -> NULL_VALUE
        cursor.getType(index) == Cursor.FIELD_TYPE_BLOB -> blobValue(cursor, index)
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
