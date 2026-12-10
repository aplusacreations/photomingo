package com.photohub.app.data

import androidx.room.withTransaction
import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.DeltaConnector
import com.photohub.app.connectors.PhotoItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Single source of truth for the gallery: the Room index. The UI observes [photos]
 * (which emits the last-known merged list immediately on launch), while [refresh]
 * pulls the live list from one connector and atomically replaces that source's rows —
 * so the grid is never blank when cached data exists, and each source refreshes
 * independently. Room's ORDER BY sortMillis interleaves all sources newest-first.
 */
class PhotoRepository(private val db: PhotoDatabase) {

    val photos: Flow<List<PhotoItem>> =
        db.photoDao().observeAll().map { rows -> rows.map { it.toPhotoItem() } }

    /**
     * Refresh one source's index rows. Delta-capable connectors with a sync baseline
     * apply just their changes in place; everything else (and a delta fallback after
     * an expired baseline) pulls the full list and atomically replaces the rows.
     */
    suspend fun refresh(connector: Connector) {
        if (connector is DeltaConnector) {
            val delta = connector.listChangedPhotos()
            if (delta != null) {
                db.withTransaction {
                    // Chunked: a mass-delete could exceed SQLite's bound-variable limit.
                    delta.deletedIds.chunked(500).forEach {
                        db.photoDao().deleteByIds(connector.key, it)
                    }
                    if (delta.upserts.isNotEmpty()) {
                        db.photoDao().upsertAll(delta.upserts.map { it.toEntity() })
                    }
                }
                return
            }
        }
        val fresh = connector.listPhotos().map { it.toEntity() }
        db.withTransaction {
            db.photoDao().clearSource(connector.key)
            db.photoDao().upsertAll(fresh)
        }
    }

    /** Drop one source's rows (used when the user disconnects that source). */
    suspend fun clearSource(sourceKey: String) {
        db.photoDao().clearSource(sourceKey)
    }
}
