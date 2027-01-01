package com.f0x1d.logfox.feature.database.impl.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.f0x1d.logfox.feature.database.api.entity.LogNoteSummaryEntity
import com.f0x1d.logfox.feature.database.impl.entity.LogNoteRoomEntity
import kotlinx.coroutines.flow.Flow

@Dao
internal interface LogNoteDao {

    // instr() instead of LIKE: user input containing % or _ would otherwise act as
    // wildcards, and LIKE needed an ESCAPE clause to be correct at all
    @Query(
        "SELECT id, log_id AS logId, date_and_time AS dateAndTime, level, tag, " +
            "substr(content, 1, :previewLength) AS contentPreview, length(content) AS contentLength, " +
            "substr(note, 1, :previewLength) AS notePreview, length(note) AS noteLength, " +
            "created_at AS createdAt " +
            "FROM LogNote ORDER BY created_at DESC, id DESC",
    )
    fun getSummariesAsFlow(previewLength: Int): Flow<List<LogNoteSummaryEntity>>

    @Query(
        "SELECT id, log_id AS logId, date_and_time AS dateAndTime, level, tag, " +
            "substr(content, 1, :previewLength) AS contentPreview, length(content) AS contentLength, " +
            "substr(note, 1, :previewLength) AS notePreview, length(note) AS noteLength, " +
            "created_at AS createdAt " +
            "FROM LogNote WHERE " +
            "instr(lower(note), lower(:query)) > 0 OR " +
            "instr(lower(content), lower(:query)) > 0 OR " +
            "instr(lower(tag), lower(:query)) > 0 " +
            "ORDER BY created_at DESC, id DESC",
    )
    fun searchSummariesAsFlow(query: String, previewLength: Int): Flow<List<LogNoteSummaryEntity>>

    /**
     * Paged read with both long columns truncated in SQLite: the content is a whole log line and
     * the note is free text, so reading them full-length for a listing is pure waste.
     */
    @Query(
        "SELECT id, log_id AS logId, date_and_time AS dateAndTime, level, tag, " +
            "substr(content, 1, :previewLength) AS contentPreview, length(content) AS contentLength, " +
            "substr(note, 1, :previewLength) AS notePreview, length(note) AS noteLength, " +
            "created_at AS createdAt " +
            "FROM LogNote ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset",
    )
    suspend fun getSummaries(limit: Int, offset: Int, previewLength: Int): List<LogNoteSummaryEntity>

    @Query("SELECT COUNT(*) FROM LogNote")
    suspend fun count(): Int

    @Query("SELECT * FROM LogNote WHERE id = :id")
    suspend fun getById(id: Long): LogNoteRoomEntity?

    @Insert
    suspend fun insert(note: LogNoteRoomEntity): Long

    @Update
    suspend fun update(note: LogNoteRoomEntity)

    @Query("UPDATE LogNote SET note = :note WHERE id = :id")
    suspend fun updateNoteText(id: Long, note: String)

    @Query("DELETE FROM LogNote WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Delete
    suspend fun delete(note: LogNoteRoomEntity)

    @Query("DELETE FROM LogNote")
    suspend fun deleteAll()
}
