package com.photohub.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Provenance marker: this local photo is known to (also) exist in Google Photos,
 * because the user imported it through the Picker flow — either the file was
 * downloaded from Google Photos, or an import matched an already-present copy.
 * Kept separate from the photos table because that one is full-replaced on every
 * refresh; keys use the same "source:id" format as [DeviceMetaEntity] (local image
 * ids are "i<mediastore-id>", so a key looks like "local:i123"). Rows for photos
 * later deleted from the device simply never render a badge — harmless.
 */
@Entity(tableName = "google_photos_meta")
data class GooglePhotosMetaEntity(
    @PrimaryKey val key: String, // "local:i<mediastore-id>"
    val importedAt: Long,
)

@Dao
interface GooglePhotosMetaDao {

    @Query("SELECT * FROM google_photos_meta")
    fun observeAll(): Flow<List<GooglePhotosMetaEntity>>

    @Upsert
    suspend fun upsertAll(rows: List<GooglePhotosMetaEntity>)
}
