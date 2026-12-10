package com.photohub.app.connectors.local

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.filenameCaptureMillis
import com.photohub.app.data.AlbumStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A local album/folder (MediaStore bucket) with its item count, for the picker.
 * [path] is the folder's relative path, shown to disambiguate same-named albums
 * (e.g. DCIM/Camera vs SdCardBackUp/DCIM/Camera).
 */
data class Album(val id: String, val name: String, val count: Int, val path: String = "")

/**
 * The device camera roll / gallery, read via MediaStore — both images and videos.
 * "Connected" means at least one read-media permission is granted. Items carry their
 * `content://` URI in [PhotoItem.path]; Coil loads image URIs directly and video URIs
 * via the VideoFrameDecoder registered in PhotoHubApp.
 *
 * Results are filtered to the albums the user selected (see [AlbumStore]); until they
 * configure a selection, a smart default includes Camera + GoPro folders only, so the
 * gallery isn't flooded with screenshots, chat images, and app assets.
 */
class LocalConnector(
    private val context: Context,
    private val albumStore: AlbumStore,
) : Connector {

    override val key: String = KEY

    override fun isConnected(): Boolean = requiredPermissions().any { has(it) }

    override suspend fun listPhotos(): List<PhotoItem> = withContext(Dispatchers.IO) {
        val rows = scan()
        val included = albumStore.includedBucketIds() ?: defaultSelection(rows.toAlbums())
        rows.filter { it.bucketId in included }.map { it.item }
    }

    /** All albums with counts, for the picker UI. */
    suspend fun albums(): List<Album> = withContext(Dispatchers.IO) {
        scan().toAlbums().sortedByDescending { it.count }
    }

    /** Result of [insertPhoto]: the new row's MediaStore id, its URI, and its bucket. */
    data class InsertedPhoto(
        val mediaId: Long,
        val uri: Uri,
        val bucketId: String?,
    )

    /**
     * Insert a new photo into Pictures/Photomingo via MediaStore (IS_PENDING while [write]
     * streams the bytes; the row is deleted on failure). Returns the new row's media id
     * (for provenance keyed "local:i<id>") and the album's bucket id so callers can add
     * it to the filter selection — a fresh Photomingo bucket wouldn't match the
     * Camera+GoPro default and the new copy would be invisible.
     * Blocking I/O — call on Dispatchers.IO (e.g. inside a download's consume lambda).
     */
    @RequiresApi(Build.VERSION_CODES.Q) // RELATIVE_PATH + IS_PENDING
    fun insertPhoto(
        name: String,
        takenAtMillis: Long?,
        write: (java.io.OutputStream) -> Unit,
    ): InsertedPhoto {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, SAVE_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            takenAtMillis?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values)
            ?: throw java.io.IOException("MediaStore refused the insert")
        try {
            (resolver.openOutputStream(uri) ?: throw java.io.IOException("Cannot write to $uri"))
                .use(write)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        val bucketId = resolver.query(uri, arrayOf(COL_BUCKET_ID), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
        return InsertedPhoto(ContentUris.parseId(uri), uri, bucketId)
    }

    private fun mimeFor(name: String): String =
        MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "image/jpeg"

    /**
     * Wrap a MediaStore URI so reads return the file's TRUE bytes. Without
     * ACCESS_MEDIA_LOCATION, Android silently redacts GPS EXIF from the stream —
     * the bytes then differ from the file on disk, which poisons content hashes
     * (false dedup mismatches) and strips location from uploaded copies.
     * Falls back to the plain URI when the permission isn't held (redacted reads
     * still work; they're just not byte-faithful).
     */
    fun originalUri(uri: Uri): Uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && has(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            MediaStore.setRequireOriginal(uri)
        } else {
            uri
        }

    /**
     * Default selection when the user hasn't configured one: Camera + GoPro folders,
     * plus the folder [insertPhoto] writes to. Without that last one a copy saved to
     * the device (Manage Copies, Google Photos import) is written but never listed on
     * an install that still has the default selection, so the action looks like a no-op
     * and repeating it piles up duplicates.
     */
    fun defaultSelection(albums: List<Album>): Set<String> {
        val picked = albums
            .filter { it.name.equals("Camera", ignoreCase = true) || it.name.contains("GoPro", ignoreCase = true) }
            .map { it.id }
            .toSet()
        // Fallback: if nothing matched (e.g. no Camera folder), include everything.
        if (picked.isEmpty()) return albums.map { it.id }.toSet()
        val own = albums.filter { it.path.trim('/').equals(SAVE_RELATIVE_PATH, ignoreCase = true) }.map { it.id }
        return picked + own
    }

    // --- MediaStore scan ----------------------------------------------------

    private data class Row(
        val item: PhotoItem,
        val bucketId: String,
        val bucketName: String,
        val relativePath: String,
    )

    private fun scan(): List<Row> {
        val rows = ArrayList<Row>()
        if (hasImageAccess()) {
            rows += query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false)
        }
        if (hasVideoAccess()) {
            rows += query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true)
        }
        return rows
    }

    private fun List<Row>.toAlbums(): List<Album> =
        groupBy { it.bucketId }
            .map { (id, list) -> Album(id, list.first().bucketName, list.size, list.first().relativePath) }

    /**
     * Images and videos share the same base MediaStore columns, so one query serves
     * both collections. (`DATE_TAKEN` is millis and may be 0; `DATE_MODIFIED` is seconds.)
     */
    private fun query(collection: Uri, isVideo: Boolean): List<Row> {
        val baseProjection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            COL_BUCKET_ID,
            COL_BUCKET_NAME,
        )
        // RELATIVE_PATH is API 29+; only query it there to keep minSdk 26 safe.
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            baseProjection + COL_RELATIVE_PATH
        } else {
            baseProjection
        }
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        val out = ArrayList<Row>()
        context.contentResolver.query(collection, projection, null, null, sortOrder)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val takenCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
            val modCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val bucketIdCol = c.getColumnIndex(COL_BUCKET_ID)
            val bucketNameCol = c.getColumnIndex(COL_BUCKET_NAME)
            val relPathCol = c.getColumnIndex(COL_RELATIVE_PATH)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val uri = ContentUris.withAppendedId(collection, id)
                val capturedMs = if (c.isNull(takenCol)) 0L else c.getLong(takenCol)
                val modifiedMs = c.getLong(modCol) * 1000L
                val captured = capturedMs.takeIf { it > 0L }
                val bucketId = if (bucketIdCol < 0 || c.isNull(bucketIdCol)) "" else c.getString(bucketIdCol)
                val bucketName = if (bucketNameCol < 0 || c.isNull(bucketNameCol)) "Unknown" else c.getString(bucketNameCol)
                val relativePath = if (relPathCol < 0 || c.isNull(relPathCol)) "" else c.getString(relPathCol)
                val name = if (c.isNull(nameCol)) "" else c.getString(nameCol)
                out += Row(
                    item = PhotoItem(
                        id = "${if (isVideo) "v" else "i"}$id", // keep image/video ids distinct
                        name = name,
                        path = uri.toString(),
                        source = key,
                        sizeBytes = if (c.isNull(sizeCol)) null else c.getLong(sizeCol),
                        contentHash = null,
                        capturedAtMillis = captured,
                        // MediaStore has no DATE_TAKEN for some files (e.g. imports whose
                        // source had no createTime) — a camera filename beats file mtime.
                        sortMillis = captured ?: filenameCaptureMillis(name) ?: modifiedMs,
                        isVideo = isVideo,
                    ),
                    bucketId = bucketId,
                    bucketName = bucketName,
                    relativePath = relativePath,
                )
            }
        }
        return out
    }

    // --- Permissions --------------------------------------------------------

    private fun has(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasImageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            has(Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            has(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasVideoAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            has(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            has(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    companion object {
        const val KEY = "local"

        /** MediaStore folder that copies saved to the device are written to. */
        private const val SAVE_RELATIVE_PATH = "Pictures/Photomingo"

        // Bucket columns are old MediaStore columns; use string names so minSdk 26 is fine.
        private const val COL_BUCKET_ID = "bucket_id"
        private const val COL_BUCKET_NAME = "bucket_display_name"
        private const val COL_RELATIVE_PATH = "relative_path"

        /** The read-media permissions appropriate to the OS version. */
        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            }

        /**
         * What to actually request: the read permissions plus ACCESS_MEDIA_LOCATION
         * (API 29+) for unredacted reads. Kept out of [requiredPermissions] so
         * "connected" never hinges on the location grant.
         */
        fun requestPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                requiredPermissions() + Manifest.permission.ACCESS_MEDIA_LOCATION
            } else {
                requiredPermissions()
            }
    }
}
