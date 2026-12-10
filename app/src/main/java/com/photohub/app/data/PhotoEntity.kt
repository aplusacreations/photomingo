package com.photohub.app.data

import androidx.room.Entity
import androidx.room.Index
import com.photohub.app.connectors.PhotoItem

/**
 * Persisted row for one photo in the local index. Keyed by (source, id) so the same
 * provider id from different sources never collides. This is the on-device index that
 * lets the gallery render instantly on launch while a refresh runs in the background.
 */
@Entity(
    tableName = "photos",
    primaryKeys = ["source", "id"],
    indices = [Index("sortMillis")], // keep newest-first ordering fast at 10k+ rows
)
data class PhotoEntity(
    val source: String,
    val id: String,
    val name: String,
    val path: String?,
    val sizeBytes: Long?,
    val contentHash: String?,
    val capturedAtMillis: Long?,
    val sortMillis: Long,
    val isVideo: Boolean = false,
)

fun PhotoEntity.toPhotoItem(): PhotoItem = PhotoItem(
    id = id,
    name = name,
    path = path,
    source = source,
    sizeBytes = sizeBytes,
    contentHash = contentHash,
    capturedAtMillis = capturedAtMillis,
    sortMillis = sortMillis,
    isVideo = isVideo,
)

fun PhotoItem.toEntity(): PhotoEntity = PhotoEntity(
    source = source,
    id = id,
    name = name,
    path = path,
    sizeBytes = sizeBytes,
    contentHash = contentHash,
    capturedAtMillis = capturedAtMillis,
    sortMillis = sortMillis,
    isVideo = isVideo,
)
