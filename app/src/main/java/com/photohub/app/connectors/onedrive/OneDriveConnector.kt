package com.photohub.app.connectors.onedrive

import com.photohub.app.BuildConfig
import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.DeltaChanges
import com.photohub.app.connectors.DeltaConnector
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.filenameCaptureMillis
import com.photohub.app.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import java.time.Instant

/**
 * OneDrive connector: list photos from /me/drive via Microsoft Graph's delta API.
 *
 * Listing uses /drive/root/delta for BOTH the full sync and incremental refreshes:
 * a full enumeration streams every item in the drive (no per-folder recursion) and
 * ends with a deltaLink; refreshes replay that link and get only what changed since
 * (see [listChangedPhotos]), so the post-upload/delete re-index is one round trip
 * instead of a multi-minute crawl. The deltaLink lives in [TokenStore] and is wiped
 * on logout, so a fresh login re-baselines.
 *
 * Content hashing: OneDrive exposes `quickXorHash` (not Dropbox's block hash). The
 * cross-source grouping will use time+size fallback for OneDrive → Local pairs until
 * the local hash scan supports both hash types. OneDrive → Dropbox pairs use the hash-
 * confirmed rail (same as before OneDrive existed — prevents false merges).
 */
class OneDriveConnector(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
) : Connector, DeltaConnector {

    override val key: String = OneDriveAuth.KEY

    // Client ID is read from BuildConfig when tokens need to be refreshed
    private val tokens: OneDriveTokenProvider?
        get() {
            val clientId = BuildConfig.ONEDRIVE_CLIENT_ID.takeIf { it.isNotBlank() } ?: return null
            return OneDriveTokenProvider(tokenStore, http, clientId)
        }

    override fun isConnected(): Boolean = tokenStore.accessToken(key) != null

    override suspend fun listPhotos(): List<PhotoItem> = withContext(Dispatchers.IO) {
        if (!isConnected()) return@withContext emptyList()
        val tokenProvider = tokens ?: return@withContext emptyList()
        val token = tokenProvider.validAccessToken()

        // Full enumeration through the delta endpoint: one paged stream over the whole
        // drive. Delta pages may repeat an item; last occurrence wins via the map.
        val out = LinkedHashMap<String, PhotoItem>()
        val deltaLink = walkDelta(token, DELTA_START_URL) { item ->
            if (item.deleted == null && item.file != null && isIndexedImage(item)) {
                out[item.id] = item.toPhotoItem()
            } else {
                out.remove(item.id)
            }
        }
        tokenStore.saveDeltaToken(key, deltaLink)
        android.util.Log.i("PhotoHub", "OneDrive: full sync done, ${out.size} images total")
        // Sort newest-first (same as Dropbox/Local).
        out.values.sortedByDescending { it.sortMillis }
    }

    /**
     * Changes since the last sync, by replaying the stored deltaLink. Null when no
     * baseline exists or the server expired it (410) — caller falls back to a full
     * [listPhotos], which writes a fresh baseline.
     */
    override suspend fun listChangedPhotos(): DeltaChanges? = withContext(Dispatchers.IO) {
        val savedLink = tokenStore.deltaToken(key) ?: return@withContext null
        if (!isConnected()) return@withContext null
        val tokenProvider = tokens ?: return@withContext null
        val token = tokenProvider.validAccessToken()

        try {
            val upserts = LinkedHashMap<String, PhotoItem>()
            val deleted = LinkedHashSet<String>()
            val deltaLink = walkDelta(token, savedLink) { item ->
                when {
                    item.deleted != null -> {
                        upserts.remove(item.id)
                        deleted.add(item.id)
                    }
                    item.file != null ->
                        if (isIndexedImage(item)) {
                            deleted.remove(item.id)
                            upserts[item.id] = item.toPhotoItem()
                        } else {
                            // Changed but no longer indexable (moved into the app
                            // folder, renamed to a non-image): drop any stale row.
                            upserts.remove(item.id)
                            deleted.add(item.id)
                        }
                    else -> Unit // folder changes don't affect the photo index
                }
            }
            tokenStore.saveDeltaToken(key, deltaLink)
            android.util.Log.i(
                "PhotoHub",
                "OneDrive delta: ${upserts.size} upserts, ${deleted.size} deletions",
            )
            DeltaChanges(upserts.values.toList(), deleted.toList())
        } catch (e: DeltaExpiredException) {
            android.util.Log.w("PhotoHub", "OneDrive delta baseline expired; full resync")
            tokenStore.saveDeltaToken(key, null)
            null
        }
    }

    /** Follow a delta page chain, feeding every item to [onItem]; returns the new deltaLink. */
    private fun walkDelta(token: String, startUrl: String, onItem: (DriveItem) -> Unit): String {
        var url: String? = startUrl
        var deltaLink: String? = null
        while (url != null) {
            val page = executeDeltaRequest(token, url)
            page.value.forEach(onItem)
            page.deltaLink?.let { deltaLink = it }
            url = page.nextLink
        }
        return deltaLink ?: throw IOException("OneDrive delta: response chain had no deltaLink")
    }

    private fun executeDeltaRequest(token: String, url: String): DeltaPage {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 410) throw DeltaExpiredException()
            if (!resp.isSuccessful) throw IOException("OneDrive ${resp.code}: $text")
            return json.decodeFromString(DeltaPage.serializer(), text)
        }
    }

    /** Server expired the saved deltaLink (HTTP 410) — a full resync is required. */
    private class DeltaExpiredException : IOException("OneDrive delta token expired")

    /** Image file outside our own app folder (the delta stream covers the whole drive). */
    private fun isIndexedImage(item: DriveItem): Boolean =
        isImage(item.name) && item.parentReference?.path?.contains("/~PhotoHub") != true

    private fun DriveItem.toPhotoItem(): PhotoItem {
        // Timestamps: lastModifiedDateTime is the OneDrive-side upload/modify
        // time — useless for cross-source grouping. fileSystemInfo carries the
        // original file mtime (same semantic as Dropbox's client_modified,
        // which for camera uploads IS the capture time); photo.takenDateTime
        // is server-extracted EXIF but OneDrive interprets EXIF local time as
        // UTC, so it can be hours off — mtime is the primary key.
        val fsModified = fileSystemInfo?.lastModifiedDateTime?.let(::parseInstant)
        val taken = photo?.takenDateTime?.let(::parseInstant)
        val serverModified = lastModifiedDateTime?.let(::parseInstant)
        // Bulk-synced libraries (e.g. Samsung Gallery -> OneDrive) stamp
        // fsModified at upload, so years-old photos sort as brand new; a
        // filename timestamp is the capture time and wins when present.
        val fromName = filenameCaptureMillis(name)
        // No filename timestamp (GoPro exports, Snapchat-*.jpg): EXIF
        // takenDateTime is zone-mislabeled (hours off) but beats an mtime
        // that was clearly re-stamped at sync — trust it only when mtime
        // is far NEWER than EXIF, else the exact mtime stays preferred.
        val takenPlausible = taken?.takeIf { it > EARLIEST_CAPTURE_MS }
        val takenOverride = takenPlausible?.takeIf {
            fsModified != null && fsModified - it > STALE_MTIME_MS
        }
        return PhotoItem(
            id = id,
            name = name,
            path = webUrl, // Store the web URL as the path
            source = key,
            sizeBytes = size,
            // "qxh:" prefix: quickXorHash is a different algorithm than
            // Dropbox's content_hash — the namespace keeps the grouping
            // veto from treating the mismatch as proof of different bytes.
            contentHash = file?.hashes?.quickXorHash?.let { "qxh:$it" },
            capturedAtMillis = null, // takenDateTime is timezone-shifted; don't trust it
            sortMillis = fromName ?: takenOverride ?: fsModified
                ?: takenPlausible ?: serverModified ?: 0L,
            isVideo = isVideo(name),
        )
    }

    /**
     * Display name of the connected account, or null on failure. Read from /me/drive's
     * owner field: the /me endpoint needs the User.Read scope, which we don't request
     * (Files.Read covers the drive, including its owner).
     */
    suspend fun fetchAccountName(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val tokenProvider = tokens ?: return@runCatching null
            val token = tokenProvider.validAccessToken()
            val request = Request.Builder()
                .url("https://graph.microsoft.com/v1.0/me/drive")
                .addHeader("Authorization", "Bearer $token")
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("OneDrive ${resp.code}: $text")
                val drive = json.decodeFromString(DriveInfo.serializer(), text)
                drive.owner?.user?.displayName?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    // --- Write ops (source manager) -------------------------------------------

    /**
     * Upload a photo's bytes to `/Photomingo/<name>` (autorename on collision).
     * Returns the server-computed hash for integrity checking (OneDrive uses quickXorHash).
     */
    suspend fun upload(
        name: String,
        sizeBytes: Long,
        open: () -> InputStream,
    ): String? = withContext(Dispatchers.IO) {
        require(sizeBytes <= MAX_UPLOAD_BYTES) { "File exceeds the 200 MB single-request upload limit" }
        val tokenProvider = tokens ?: throw IOException("OneDrive not connected")
        val token = tokenProvider.validAccessToken()

        val conflictBehavior = "replace"  // We'll handle conflicts by overwriting with autorename
        val headers = buildString {
            append("Content-Type: application/json\r\n")
            append("Authorization: Bearer $token\r\n")
        }

        val body = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA
            override fun contentLength() = sizeBytes
            override fun writeTo(sink: BufferedSink) {
                open().source().use { sink.writeAll(it) }
            }
        }

        // OneDrive PUT upload endpoint: /drive/root:/Photomingo/{filename}:/content
        // If file exists, returns 409; handle by renaming
        val encodedName = urlEncode(name)
        val request = Request.Builder()
            .url("https://graph.microsoft.com/v1.0/me/drive/root:/Photomingo/$encodedName:/content")
            .addHeader("Authorization", "Bearer $token")
            .put(body)
            .build()

        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            when (resp.code) {
                201, 200 -> {
                    // Success; return the quickXorHash
                    val item = json.decodeFromString(DriveItem.serializer(), text)
                    item.file?.hashes?.quickXorHash
                }
                409 -> {
                    // Conflict: file exists. Try with a numbered name
                    val withoutExt = name.substringBeforeLast('.')
                    val ext = name.substringAfterLast('.', "")
                    val newName = if (ext.isEmpty()) "$withoutExt (1)" else "$withoutExt (1).$ext"
                    upload(newName, sizeBytes, open)
                }
                else -> throw IOException("OneDrive upload ${resp.code}: $text")
            }
        }
    }

    /** Delete a file by ID. Moves to recycle bin (soft delete). */
    suspend fun delete(id: String): Unit = withContext(Dispatchers.IO) {
        val tokenProvider = tokens ?: throw IOException("OneDrive not connected")
        val token = tokenProvider.validAccessToken()

        val request = Request.Builder()
            .url("https://graph.microsoft.com/v1.0/me/drive/items/$id")
            .addHeader("Authorization", "Bearer $token")
            .delete()
            .build()

        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 204) {
                throw IOException("OneDrive delete ${resp.code}: ${resp.body?.string().orEmpty()}")
            }
        }
    }

    /** Stream a file's original bytes (by id) into [consume]; returns its result. */
    suspend fun <T> download(id: String, consume: (InputStream) -> T): T = withContext(Dispatchers.IO) {
        val tokenProvider = tokens ?: throw IOException("OneDrive not connected")
        val token = tokenProvider.validAccessToken()

        val request = Request.Builder()
            .url("https://graph.microsoft.com/v1.0/me/drive/items/$id/content")
            .addHeader("Authorization", "Bearer $token")
            .build()

        http.newCall(request).execute().use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null) {
                throw IOException("OneDrive download ${resp.code}: ${resp.body?.string().orEmpty()}")
            }
            consume(body.byteStream())
        }
    }

    /**
     * Small NON-CROP thumbnail bytes for [id] (the crop variants used for grid tiles
     * would hash differently from the full frame). Tries a 128px custom size, falls
     * back to the stock "small" (96px). Returns null when the server has no thumbnail
     * for the item (permanent — don't retry); throws on transport/auth errors so the
     * caller retries later.
     */
    suspend fun fetchThumbnail(id: String): ByteArray? = withContext(Dispatchers.IO) {
        val tokenProvider = tokens ?: throw IOException("OneDrive not connected")
        val token = tokenProvider.validAccessToken()
        var lastCode = 0
        for (size in listOf("c128x128", "small")) {
            val request = Request.Builder()
                .url("https://graph.microsoft.com/v1.0/me/drive/items/$id/thumbnails/0/$size/content")
                .addHeader("Authorization", "Bearer $token")
                .build()
            http.newCall(request).execute().use { resp ->
                val body = resp.body
                if (resp.isSuccessful && body != null) return@withContext body.bytes()
                lastCode = resp.code
            }
        }
        // 4xx = the item genuinely has no thumbnail; anything else is transient.
        if (lastCode in 400..499) null else throw IOException("OneDrive thumbnail failed: HTTP $lastCode")
    }

    /** Best-effort server-side revoke, then drop credentials. */
    suspend fun disconnect(): Unit = withContext(Dispatchers.IO) {
        // OneDrive doesn't have a simple token revoke endpoint; just clear the stored token.
        // The user can revoke access in their Microsoft account settings if needed.
        tokenStore.clear(key)
    }

    /** URL-encode a string for use in a path (preserves slashes). */
    private fun urlEncode(s: String): String = buildString {
        for (ch in s) {
            when {
                ch.isLetterOrDigit() || ch in "._-~" -> append(ch)
                else -> append("%${ch.code.toString(16).padStart(2, '0')}")
            }
        }
    }

    private fun isImage(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS

    private fun isVideo(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in VIDEO_EXTS

    private fun parseInstant(value: String): Long? =
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()

    companion object {
        /** files/upload single-request limit; larger files need session-based upload. */
        const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024

        /** mtime this far after EXIF taken = a sync-time re-stamp, not the capture. */
        private const val STALE_MTIME_MS = 48L * 60 * 60 * 1000

        /** EXIF years before 2000 are camera-default garbage (e.g. epoch). */
        private const val EARLIEST_CAPTURE_MS = 946_684_800_000L

        /** Full-drive delta enumeration start; \$top caps items per page (server may lower it). */
        private const val DELTA_START_URL =
            "https://graph.microsoft.com/v1.0/me/drive/root/delta?\$top=500"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp")
        private val VIDEO_EXTS = setOf("mp4", "mov", "avi", "mkv", "flv", "wmv", "webm", "m4v")
    }
}

// --- JSON models (only the fields we consume) ------------------------------------

@Serializable
private data class DeltaPage(
    val value: List<DriveItem> = emptyList(),
    @SerialName("@odata.nextLink") val nextLink: String? = null,
    @SerialName("@odata.deltaLink") val deltaLink: String? = null,
)

@Serializable
private data class DriveItem(
    val id: String = "",
    val name: String = "",
    val size: Long? = null,
    @SerialName("lastModifiedDateTime") val lastModifiedDateTime: String? = null,
    @SerialName("webUrl") val webUrl: String? = null,
    val file: FileType? = null,
    val folder: FolderType? = null,
    @SerialName("fileSystemInfo") val fileSystemInfo: FileSystemInfo? = null,
    val photo: PhotoFacet? = null,
    val deleted: DeletedFacet? = null,
    @SerialName("parentReference") val parentReference: ParentReference? = null,
)

@Serializable
private data class DeletedFacet(val state: String? = null)

@Serializable
private data class ParentReference(
    /** Graph path of the containing folder, e.g. "/drive/root:/Pictures". */
    val path: String? = null,
)

@Serializable
private data class FileSystemInfo(
    @SerialName("lastModifiedDateTime") val lastModifiedDateTime: String? = null,
)

@Serializable
private data class PhotoFacet(
    @SerialName("takenDateTime") val takenDateTime: String? = null,
)

@Serializable
private data class FileType(
    val mimeType: String? = null,
    val hashes: FileHashes? = null,
)

@Serializable
private data class FileHashes(
    @SerialName("quickXorHash") val quickXorHash: String? = null,
)

@Serializable
private data class FolderType(val childCount: Int? = null)

@Serializable
private data class DriveInfo(
    val owner: DriveOwner? = null,
)

@Serializable
private data class DriveOwner(
    val user: DriveUser? = null,
)

@Serializable
private data class DriveUser(
    @SerialName("displayName") val displayName: String? = null,
)
