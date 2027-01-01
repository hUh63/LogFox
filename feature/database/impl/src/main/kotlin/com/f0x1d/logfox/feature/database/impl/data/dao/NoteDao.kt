package com.f0x1d.logfox.feature.database.impl.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.f0x1d.logfox.feature.database.api.entity.NoteSummaryEntity
import com.f0x1d.logfox.feature.database.impl.entity.NoteRoomEntity
import kotlinx.coroutines.flow.Flow

@Dao
internal interface NoteDao {

    @Query("SELECT * FROM Note ORDER BY updated_at DESC")
    fun getAllAsFlow(): Flow<List<NoteRoomEntity>>

    @Query(
        "SELECT * FROM Note WHERE " +
            "instr(lower(title), lower(:query)) > 0 OR " +
            "instr(lower(body), lower(:query)) > 0 " +
            "ORDER BY updated_at DESC",
    )
    fun searchAsFlow(query: String): Flow<List<NoteRoomEntity>>

    @Query("SELECT * FROM Note WHERE id = :id")
    suspend fun getById(id: Long): NoteRoomEntity?

    /**
     * Paged, body-truncated read. `substr` runs in SQLite, so a large body is never materialised
     * in the JVM just to be cut down here, and `LIMIT` keeps the row count off the table size.
     */
    @Query(
        "SELECT id, title, substr(body, 1, :previewLength) AS preview, " +
            "length(body) AS bodyLength, created_at AS createdAt, updated_at AS updatedAt " +
            "FROM Note " +
            "WHERE (:sinceMs IS NULL OR updated_at >= :sinceMs) " +
            "AND (:untilMs IS NULL OR updated_at <= :untilMs) " +
            "ORDER BY updated_at DESC, id DESC LIMIT :limit OFFSET :offset",
    )
    suspend fun getSummaries(
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<NoteSummaryEntity>

    /**
     * Paged search over title/body with the body truncated in SQLite.
     *
     * `instr(lower(...))` instead of LIKE: user input containing % or _ would otherwise act as
     * wildcards. The row limit and the truncation both happen in SQLite, so a search never
     * materialises the whole table.
     */
    @Query(
        "SELECT id, title, substr(body, 1, :previewLength) AS preview, " +
            "length(body) AS bodyLength, created_at AS createdAt, updated_at AS updatedAt " +
            "FROM Note WHERE (instr(lower(title), lower(:query)) > 0 " +
            "OR instr(lower(body), lower(:query)) > 0) " +
            "AND (:sinceMs IS NULL OR updated_at >= :sinceMs) " +
            "AND (:untilMs IS NULL OR updated_at <= :untilMs) " +
            "ORDER BY updated_at DESC, id DESC LIMIT :limit OFFSET :offset",
    )
    suspend fun searchSummaries(
        query: String,
        limit: Int,
        offset: Int,
        previewLength: Int,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<NoteSummaryEntity>

    /**
     * Live version of [getSummaries] for the list screen.
     *
     * The screen used to collect every note with its whole body and render a page of it: a
     * note holding a pasted log dump made every keystroke in the search field copy megabytes.
     */
    @Query(
        "SELECT id, title, substr(body, 1, :previewLength) AS preview, " +
            "length(body) AS bodyLength, created_at AS createdAt, updated_at AS updatedAt " +
            "FROM Note ORDER BY updated_at DESC",
    )
    fun getSummariesAsFlow(previewLength: Int): Flow<List<NoteSummaryEntity>>

    /**
     * Live search over title/body with the body truncated in SQLite.
     *
     * No LIMIT on purpose: the list shows everything that matches, exactly like the full read
     * it replaces - only the bodies stop being copied.
     */
    @Query(
        "SELECT id, title, substr(body, 1, :previewLength) AS preview, " +
            "length(body) AS bodyLength, created_at AS createdAt, updated_at AS updatedAt " +
            "FROM Note WHERE instr(lower(title), lower(:query)) > 0 " +
            "OR instr(lower(body), lower(:query)) > 0 " +
            "ORDER BY updated_at DESC",
    )
    fun searchSummariesAsFlow(query: String, previewLength: Int): Flow<List<NoteSummaryEntity>>

    @Query("SELECT COUNT(*) FROM Note")
    suspend fun count(): Int

    @Query("SELECT * FROM Note WHERE id = :id")
    fun getByIdAsFlow(id: Long): Flow<NoteRoomEntity?>

    @Insert
    suspend fun insert(note: NoteRoomEntity): Long

    @Update
    suspend fun update(note: NoteRoomEntity)

    @Delete
    suspend fun delete(note: NoteRoomEntity)

    @Query("DELETE FROM Note")
    suspend fun deleteAll()
}
