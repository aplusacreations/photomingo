package com.photohub.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Per-photo device-type cache, filled by a background EXIF scan of local photos.
 * Kept separate from the photos table because that one is full-replaced on every
 * refresh — this survives, so each file's EXIF is read exactly once. A row with a
 * null [deviceType] means "inspected, nothing recognizable" (so we don't retry).
 */
@Entity(tableName = "device_meta")
data class DeviceMetaEntity(
    @PrimaryKey val key: String, // "source:id"
    val deviceType: String?,
)

@Dao
interface DeviceMetaDao {

    @Query("SELECT * FROM device_meta")
    fun observeAll(): Flow<List<DeviceMetaEntity>>

    @Query("SELECT `key` FROM device_meta")
    suspend fun knownKeys(): List<String>

    @Upsert
    suspend fun upsertAll(rows: List<DeviceMetaEntity>)
}
