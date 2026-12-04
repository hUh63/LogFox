package com.f0x1d.logfox.feature.database.api.data

import com.f0x1d.logfox.feature.database.api.entity.NoteEntity
import kotlinx.coroutines.flow.Flow

interface NoteDataSource {

    fun getAllAsFlow(): Flow<List<NoteEntity>>

    fun searchAsFlow(query: String): Flow<List<NoteEntity>>

    suspend fun getById(id: Long): NoteEntity?

    fun getByIdAsFlow(id: Long): Flow<NoteEntity?>

    suspend fun insert(note: NoteEntity): Long

    suspend fun update(note: NoteEntity)

    suspend fun delete(note: NoteEntity)

    suspend fun deleteAll()
}
