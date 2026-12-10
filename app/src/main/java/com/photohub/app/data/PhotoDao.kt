package com.photohub.app.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface PhotoDao {

    /** Observe the whole index, newest-first. Emits again whenever the table changes. */
    @Query("SELECT * FROM photos ORDER BY sortMillis DESC")
    fun observeAll(): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photos WHERE source = :source")
    suspend fun bySource(source: String): List<PhotoEntity>

    @Query("SELECT * FROM photos")
    suspend fun all(): List<PhotoEntity>

    @Upsert
    suspend fun upsertAll(items: List<PhotoEntity>)

    @Query("DELETE FROM photos WHERE source = :source AND id IN (:ids)")
    suspend fun deleteByIds(source: String, ids: List<String>)

    @Query("DELETE FROM photos WHERE source = :source")
    suspend fun clearSource(source: String)
}
