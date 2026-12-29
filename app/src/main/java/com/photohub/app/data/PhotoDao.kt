package com.photohub.app.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * The list queries are [Transaction]s because a large library does not fit in one
 * CursorWindow: SQLite re-runs the query for each further window, and without a
 * transaction a refresh that adds or removes photos in between shifts the rows (some
 * read twice, some missed) or crashes the read with "Couldn't read row N".
 */
@Dao
interface PhotoDao {

    /** Observe the whole index, newest-first. Emits again whenever the table changes. */
    @Transaction
    @Query("SELECT * FROM photos ORDER BY sortMillis DESC")
    fun observeAll(): Flow<List<PhotoEntity>>

    @Transaction
    @Query("SELECT * FROM photos WHERE source = :source")
    suspend fun bySource(source: String): List<PhotoEntity>

    @Transaction
    @Query("SELECT * FROM photos")
    suspend fun all(): List<PhotoEntity>

    @Upsert
    suspend fun upsertAll(items: List<PhotoEntity>)

    @Query("DELETE FROM photos WHERE source = :source AND id IN (:ids)")
    suspend fun deleteByIds(source: String, ids: List<String>)

    @Query("DELETE FROM photos WHERE source = :source")
    suspend fun clearSource(source: String)
}
