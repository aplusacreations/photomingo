package com.photohub.app.connectors.dropbox

import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.PhotoItem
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
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Read-only Dropbox connector for Phase 0: authenticate (see [DropboxAuth]), list all
 * images via `files/list_folder`, and fetch thumbnails via `files/get_thumbnail_v2`.
 *
 * Photos are ordinary files in Dropbox, so we filter by extension. `content_hash` is
 * captured now because the Phase 2 dedup fingerprint will use it.
 */
class DropboxConnector(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
) : Connector {

    override val key: String = DropboxAuth.KEY

    private val tokens = DropboxTokenProvider(tokenStore, http)

    override fun isConnected(): Boolean = tokenStore.accessToken(key) != null

    override suspend fun listPhotos(): List<PhotoItem> = withContext(Dispatchers.IO) {
        if (!isConnected()) return@withContext emptyList()
        val token = tokens.validAccessToken()

        val out = mutableListOf<PhotoItem>()
        var page = listFolder(token)
        out += page.entries.toPhotoItems()
        while (page.hasMore) {
            page = listFolderContinue(token, page.cursor)
            out += page.entries.toPhotoItems()
        }
        // Dropbox has no server-side date sort; order newest-first client-side.
        out.sortedByDescending { it.sortMillis }
    }

    // Thumbnails are fetched and cached by Coil via DropboxThumbnailFetcher.

    /**
     * Identity of the connected account, or null on failure. The label is display-only:
     * one email (and display name) can belong to several Dropbox accounts, so it carries
     * the team name when there is one, and only `account_id` identifies the account.
     */
    suspend fun fetchAccount(): DropboxAccount? = withContext(Dispatchers.IO) {
        runCatching {
            val token = tokens.validAccessToken()
            val request = Request.Builder()
                .url("https://api.dropboxapi.com/2/users/get_current_account")
                .addHeader("Authorization", "Bearer $token")
                .post("null".toRequestBody(JSON_MEDIA))
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("Dropbox ${resp.code}: $text")
                val account = json.decodeFromString(AccountInfo.serializer(), text)
                val name = account.name?.displayName?.takeIf { it.isNotBlank() } ?: account.email
                val team = account.team?.name?.takeIf { it.isNotBlank() }
                DropboxAccount(
                    id = account.accountId,
                    label = if (name != null && team != null) "$name ($team)" else name ?: team,
                )
            }
        }.getOrNull()
    }

    // --- Write ops (source manager) -------------------------------------------

    /**
     * Upload a photo's bytes to `/Photomingo/<name>` (autorename on collision), setting
     * `client_modified` to the capture time so date sort + time-based grouping work for
     * the new copy. Returns the server-computed content hash for integrity checking.
     * [open] may be invoked more than once (OkHttp retries), so it must return a fresh
     * stream each time. Files over [MAX_UPLOAD_BYTES] need upload sessions — not in v1.
     */
    suspend fun upload(
        name: String,
        sizeBytes: Long,
        clientModifiedMillis: Long?,
        open: () -> InputStream,
    ): String? = withContext(Dispatchers.IO) {
        require(sizeBytes <= MAX_UPLOAD_BYTES) { "File exceeds the 150 MB single-request upload limit" }
        val token = tokens.validAccessToken()
        // Header values must be ASCII; the file name may not be, so escape it.
        val arg = buildString {
            append("""{"path":"${jsonAscii("/Photomingo/$name")}","mode":"add","autorename":true,"mute":true""")
            clientModifiedMillis?.let { append(""","client_modified":"${formatDropboxTime(it)}"""") }
            append("}")
        }
        val body = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA
            override fun contentLength() = sizeBytes
            override fun writeTo(sink: BufferedSink) {
                open().source().use { sink.writeAll(it) }
            }
        }
        val request = Request.Builder()
            .url("https://content.dropboxapi.com/2/files/upload")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Dropbox-API-Arg", arg)
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw dropboxError(resp.code, text)
            json.decodeFromString(UploadResult.serializer(), text).contentHash
        }
    }

    /** Delete a file (by id or path). Soft on Dropbox's side: recoverable for ~30 days. */
    suspend fun delete(pathOrId: String): Unit = withContext(Dispatchers.IO) {
        val token = tokens.validAccessToken()
        val request = Request.Builder()
            .url("https://api.dropboxapi.com/2/files/delete_v2")
            .addHeader("Authorization", "Bearer $token")
            .post("""{"path":"$pathOrId"}""".toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw dropboxError(resp.code, resp.body?.string().orEmpty())
        }
    }

    /** Stream a file's original bytes (by id) into [consume]; returns its result. */
    suspend fun <T> download(id: String, consume: (InputStream) -> T): T = withContext(Dispatchers.IO) {
        val token = tokens.validAccessToken()
        val request = Request.Builder()
            .url("https://content.dropboxapi.com/2/files/download")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Dropbox-API-Arg", """{"path":"$id"}""")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        http.newCall(request).execute().use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null) {
                throw dropboxError(resp.code, resp.body?.string().orEmpty())
            }
            consume(body.byteStream())
        }
    }

    /**
     * Small thumbnails for up to 25 files in one call (`get_thumbnail_batch`), keyed by
     * the requested path/id. Sizes use mode "strict" (scale-to-fit, NO crop — a cropped
     * thumbnail would hash differently from the full frame). Entries the server can't
     * thumbnail map to null (permanent — don't retry); transport errors throw.
     */
    suspend fun fetchThumbnails(ids: List<String>): Map<String, ByteArray?> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyMap()
        require(ids.size <= THUMBNAIL_BATCH_MAX) { "get_thumbnail_batch takes at most 25 entries" }
        val token = tokens.validAccessToken()
        val entries = ids.joinToString(",") {
            """{"path":"${jsonAscii(it)}","format":"jpeg","size":"w128h128","mode":"strict"}"""
        }
        val request = Request.Builder()
            .url("https://content.dropboxapi.com/2/files/get_thumbnail_batch")
            .addHeader("Authorization", "Bearer $token")
            .post("""{"entries":[$entries]}""".toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Dropbox thumbnails ${resp.code}: $text")
            val result = json.decodeFromString(ThumbnailBatchResult.serializer(), text)
            // Response entries come back in request order.
            ids.zip(result.entries).associate { (id, entry) ->
                id to entry.thumbnail
                    ?.takeIf { entry.tag == "success" }
                    ?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
            }
        }
    }

    /** Best-effort server-side revoke (also kills the refresh token), then drop credentials. */
    suspend fun disconnect(): Unit = withContext(Dispatchers.IO) {
        tokenStore.accessToken(key)?.let { token ->
            runCatching {
                val request = Request.Builder()
                    .url("https://api.dropboxapi.com/2/auth/token/revoke")
                    .addHeader("Authorization", "Bearer $token")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                http.newCall(request).execute().close()
            }
        }
        tokenStore.clear(key)
    }

    // --- Dropbox HTTP calls -------------------------------------------------

    private fun listFolder(token: String): ListFolderResult {
        // Note: include_media_info (EXIF time_taken) is deprecated and ignored by
        // list_folder since Dec 2019, so client_modified is the best timestamp we get —
        // for camera uploads it equals the capture time.
        val body = """{"path":"","recursive":true,"limit":2000}"""
            .toRequestBody(JSON_MEDIA)
        return postRpc(token, "https://api.dropboxapi.com/2/files/list_folder", body)
    }

    private fun listFolderContinue(token: String, cursor: String): ListFolderResult {
        val body = """{"cursor":"$cursor"}""".toRequestBody(JSON_MEDIA)
        return postRpc(token, "https://api.dropboxapi.com/2/files/list_folder/continue", body)
    }

    private fun postRpc(token: String, url: String, body: okhttp3.RequestBody): ListFolderResult {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Dropbox ${resp.code}: $text")
            return json.decodeFromString(ListFolderResult.serializer(), text)
        }
    }

    // --- Mapping ------------------------------------------------------------

    private fun List<Entry>.toPhotoItems(): List<PhotoItem> =
        filter { it.tag == "file" && isImage(it.name) }
            .map { e ->
                val modified = e.clientModified?.let(::parseInstant)
                    ?: e.serverModified?.let(::parseInstant)
                PhotoItem(
                    id = e.id,
                    name = e.name,
                    path = e.pathLower,
                    source = key,
                    sizeBytes = e.size,
                    contentHash = e.contentHash,
                    // The API exposes no true capture time (see listFolder note);
                    // client_modified stands in for both sorting and dedup grouping.
                    capturedAtMillis = null,
                    sortMillis = modified ?: 0L,
                )
            }

    private fun isImage(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS

    private fun parseInstant(value: String): Long? =
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()

    /** Tokens granted before files.content.write get a typed error so the UI can re-auth. */
    private fun dropboxError(code: Int, text: String): IOException = when {
        // Token-level: the session predates the scope; a re-connect fixes it.
        "missing_scope" in text ->
            DropboxMissingScopeException("Dropbox needs to be re-connected for write access")
        // App-level: the scope isn't enabled in the Dropbox App Console — re-connecting
        // won't help until the app owner flips it (Permissions tab), so no re-auth offer.
        "does not have the required scope" in text ->
            IOException("Dropbox app setup: enable files.content.write in the App Console, then re-connect")
        else -> IOException("Dropbox $code: $text")
    }

    /** Escape a string for a JSON value inside an ASCII-only HTTP header. */
    private fun jsonAscii(s: String): String = buildString {
        for (ch in s) when {
            ch == '"' || ch == '\\' -> append('\\').append(ch)
            ch.code < 0x20 || ch.code > 0x7e -> append("\\u%04x".format(ch.code))
            else -> append(ch)
        }
    }

    /** Dropbox timestamps take whole-second ISO instants ("2015-05-12T15:50:38Z"). */
    private fun formatDropboxTime(millis: Long): String =
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(millis).truncatedTo(ChronoUnit.SECONDS))

    companion object {
        /** files/upload single-request limit; larger files need upload sessions. */
        const val MAX_UPLOAD_BYTES = 150L * 1024 * 1024

        /** Server-side cap on entries per get_thumbnail_batch call. */
        const val THUMBNAIL_BATCH_MAX = 25

        private val JSON_MEDIA = "application/json".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp")
    }
}

/** The connected Dropbox session lacks a required scope; the user must re-consent. */
class DropboxMissingScopeException(message: String) : IOException(message)

/** The connected account: [id] is Dropbox's `account_id`, [label] is for display only. */
data class DropboxAccount(val id: String, val label: String?)

// --- JSON models (only the fields we consume) -------------------------------

@Serializable
private data class ListFolderResult(
    val entries: List<Entry> = emptyList(),
    val cursor: String = "",
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
private data class Entry(
    @SerialName(".tag") val tag: String = "",
    val name: String = "",
    val id: String = "",
    @SerialName("path_lower") val pathLower: String? = null,
    val size: Long? = null,
    @SerialName("content_hash") val contentHash: String? = null,
    @SerialName("client_modified") val clientModified: String? = null,
    @SerialName("server_modified") val serverModified: String? = null,
)

@Serializable
private data class ThumbnailBatchResult(
    val entries: List<ThumbnailBatchEntry> = emptyList(),
)

@Serializable
private data class ThumbnailBatchEntry(
    @SerialName(".tag") val tag: String = "",
    val thumbnail: String? = null, // base64 JPEG when tag == "success"
)

@Serializable
private data class UploadResult(
    @SerialName("content_hash") val contentHash: String? = null,
)

@Serializable
private data class AccountInfo(
    @SerialName("account_id") val accountId: String,
    val name: AccountName? = null,
    val email: String? = null,
    val team: AccountTeam? = null, // absent for personal accounts
)

@Serializable
private data class AccountTeam(
    val name: String? = null,
)

@Serializable
private data class AccountName(
    @SerialName("display_name") val displayName: String? = null,
)
