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

    override fun copyForRead(databasePath: String): File {
        val source = File(databasePath)
        if (!source.exists()) throw FileNotFoundException("database not found: $databasePath")

        val directory = File(File(context.cacheDir, COPY_DIRECTORY), directoryName(databasePath))

        // A copy made earlier (with its own WAL next to it) must never be reused: it would show
        // rows that are long gone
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

    override suspend fun tables(databasePath: String): List<String> = withContext(ioDispatcher) {
        openReadOnly(databasePath) { database ->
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
        openReadOnly(databasePath) { database ->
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

    private fun <T> openReadOnly(databasePath: String, block: (SQLiteDatabase) -> T): T {
        val copy = copyForRead(databasePath)

        val database = SQLiteDatabase.openDatabase(
            copy.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        )

        return database.use { sqliteDatabase -> block(sqliteDatabase) }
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
