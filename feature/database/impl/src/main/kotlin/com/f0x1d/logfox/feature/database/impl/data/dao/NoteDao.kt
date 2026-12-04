package com.f0x1d.logfox.feature.database.impl.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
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
