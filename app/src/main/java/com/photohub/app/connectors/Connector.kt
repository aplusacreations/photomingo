package com.photohub.app.connectors

/**
 * A single photo surfaced by a connector, before any cross-cloud dedup.
 *
 * Only the fields Phase 0 needs are here; the dedup fingerprint (perceptual hash,
 * parsed capture instant, etc.) is layered on in Phase 2.
 */
data class PhotoItem(
    val id: String,               // provider-native id (e.g. Dropbox "id:abc123")
    val name: String,             // file name as stored in the provider
    val path: String?,            // provider path if applicable (Dropbox path_lower)
    val source: String,           // connector key, e.g. "dropbox"
    val sizeBytes: Long?,
    val contentHash: String?,     // provider byte hash (Dropbox content_hash), if any
    val capturedAtMillis: Long?,  // true capture time (EXIF/media_info), if exposed
    val sortMillis: Long = 0L,    // capture time, else modified time; for newest-first order
    val isVideo: Boolean = false, // true for video items (shown with a play badge)
)

/**
 * A read-only source of photos. v1 connectors only authenticate, list images, and
 * fetch thumbnails; write/propagation is deliberately a v2 concern.
 *
 * The interface is intentionally small so later connectors (OneDrive, Google Drive,
 * local MediaStore, and eventually pCloud / a generic WebDAV connector) can reuse it.
 */
interface Connector {
    /** Stable key identifying the source, e.g. "dropbox". */
    val key: String

    /** True once we hold a usable (possibly refreshable) token for this source. */
    fun isConnected(): Boolean

    /** List image items, paging internally until exhausted. */
    suspend fun listPhotos(): List<PhotoItem>
}

/** Incremental changes since the last sync: rows to upsert and provider ids to drop. */
data class DeltaChanges(
    val upserts: List<PhotoItem>,
    val deletedIds: List<String>,
)

/**
 * A connector that can list only what changed since its last full or incremental sync
 * (e.g. OneDrive's delta API). The repository applies [listChangedPhotos] results
 * in-place instead of re-fetching the whole library, which turns the multi-minute
 * post-upload/delete refresh into a single round trip.
 */
interface DeltaConnector {
    /**
     * Changes since the last sync, or null when no baseline exists (never synced, or
     * the provider expired the delta token) — the caller must fall back to a full
     * [Connector.listPhotos], which establishes a fresh baseline.
     */
    suspend fun listChangedPhotos(): DeltaChanges?
}
