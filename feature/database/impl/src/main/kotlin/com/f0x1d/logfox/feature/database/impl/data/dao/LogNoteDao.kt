package com.f0x1d.logfox.feature.database.impl.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.f0x1d.logfox.feature.database.impl.entity.LogNoteRoomEntity
import kotlinx.coroutines.flow.Flow

@Dao
internal interface LogNoteDao {

    @Query("SELECT * FROM LogNote ORDER BY created_at DESC")
    fun getAllAsFlow(): Flow<List<LogNoteRoomEntity>>

    @Query("SELECT * FROM LogNote ORDER BY created_at DESC")
    suspend fun getAll(): List<LogNoteRoomEntity>

    @Query("SELECT * FROM LogNote WHERE id = :id")
    suspend fun getById(id: Long): LogNoteRoomEntity?

    @Insert
    suspend fun insert(note: LogNoteRoomEntity): Long

    @Update
    suspend fun update(note: LogNoteRoomEntity)

    @Delete
    suspend fun delete(note: LogNoteRoomEntity)

    @Query("DELETE FROM LogNote")
    suspend fun deleteAll()
}
