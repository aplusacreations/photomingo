package com.photohub.app.connectors.pcloud

import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.filenameCaptureMillis
import com.photohub.app.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * pCloud connector: lists the whole account via `listfolder` (see [crawl]), serves
 * thumbnails through `getthumb`, originals through `getfilelink`, and supports the
 * manage-copies write ops (`uploadfile` into `/Photomingo`, `deletefile`).
 *
 * API conventions (all handled in [call]): every method is a GET/POST on the
 * per-account host saved at login (`api.pcloud.com` or `eapi.pcloud.com`), auth is a
 * bearer header, and failures come back as HTTP 200 with a non-zero `result` code —
 * so success is decided by the JSON, never the status line.
 *
 * Content hashing: pCloud's `hash` is a proprietary checksum with no local
 * equivalent (like WebDAV, it gets no server-hash grouping; `checksumfile` offers
 * sha1/md5, which the local scan does not compute). It is exposed "pch:"-namespaced
 * so caches invalidate on edits and the grouping veto stays type-safe; app-round-
 * tripped copies get their real identity hashes recorded by the ViewModel, and
 * everything else groups on the time/size + dHash tiers.
 */
class PCloudConnector(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
) : Connector {

    override val key: String = PCloudAuth.KEY

    override fun isConnected(): Boolean = tokenStore.accessToken(key) != null

    /** Persisted at login from the redirect's `hostname`; US host when absent. */
    private fun apiHost(): String = tokenStore.serverUrl(key) ?: PCloudAuth.DEFAULT_API_HOST

    private fun token(): String = tokenStore.accessToken(key) ?: throw IOException("pCloud not connected")

    override suspend fun listPhotos(): List<PhotoItem> = withContext(Dispatchers.IO) {
        if (!isConnected()) return@withContext emptyList()
        val out = ArrayList<PhotoItem>()
        crawl(out)
        android.util.Log.i("PhotoHub", "pCloud: listed ${out.size} photos/videos")
        out.sortedByDescending { it.sortMillis }
    }

    /**
     * Breadth-first listing from the root. Each folder is first asked for its whole
     * subtree (`recursive=1`); pCloud answers that with the undocumented result 1101
     * "Invalid request" for some folders (the root, at least), in which case the
     * folder is listed flat and its subfolders queued. Capped so a pathological tree
     * cannot spin forever.
     */
    private fun crawl(out: MutableList<PhotoItem>) {
        val queue = ArrayDeque<Pair<Long, String>>().apply { add(0L to "") }
        var requests = 0
        var flatFolders = 0
        while (queue.isNotEmpty()) {
            if (++requests > MAX_CRAWL_REQUESTS) {
                android.util.Log.w("PhotoHub", "pCloud: crawl capped at $MAX_CRAWL_REQUESTS folders")
                break
            }
            val (folderId, path) = queue.removeFirst()
            val subtree = try {
                listFolder(folderId, recursive = true)
            } catch (e: PCloudApiException) {
                if (e.code != RESULT_INVALID_REQUEST) throw e
                null
            }
            if (subtree != null) {
                walk(subtree, path, out)
                continue
            }
            flatFolders++
            for (child in listFolder(folderId, recursive = false).contents.orEmpty()) {
                val childPath = "$path/${child.name}"
                if (child.isfolder) {
                    child.folderid?.let { queue.add(it to childPath) }
                } else if (child.fileid != null && (isImage(child) || isVideo(child))) {
                    out += child.toPhotoItem(childPath)
                }
            }
        }
        android.util.Log.i("PhotoHub", "pCloud: crawl used $requests requests ($flatFolders listed flat)")
    }

    private fun listFolder(folderId: Long, recursive: Boolean): Meta {
        val params = if (recursive) {
            arrayOf("folderid" to folderId.toString(), "recursive" to "1")
        } else {
            arrayOf("folderid" to folderId.toString())
        }
        val meta = call("listfolder", *params)["metadata"]
            ?: throw IOException("pCloud listfolder: no metadata")
        return json.decodeFromJsonElement(Meta.serializer(), meta)
    }

    /** Add every image/video in an already-recursive [folder] listing. */
    private fun walk(folder: Meta, parentPath: String, out: MutableList<PhotoItem>) {
        for (child in folder.contents.orEmpty()) {
            val path = "$parentPath/${child.name}"
            if (child.isfolder) {
                walk(child, path, out)
            } else if (child.fileid != null && (isImage(child) || isVideo(child))) {
                out += child.toPhotoItem(path)
            }
        }
    }

    private fun Meta.toPhotoItem(fullPath: String): PhotoItem {
        // pCloud keeps the uploader's mtime in `modified` (the desktop/mobile clients
        // preserve it), which for camera files is the capture time; a filename
        // timestamp is more trustworthy still and wins when present.
        val modified = modified?.let(::parseDate)
        val created = created?.let(::parseDate)
        return PhotoItem(
            id = fileid.toString(),
            name = name,
            path = fullPath,
            source = key,
            sizeBytes = size,
            contentHash = hash?.let { "pch:$it" },
            capturedAtMillis = null,
            sortMillis = filenameCaptureMillis(name) ?: modified ?: created ?: 0L,
            isVideo = isVideo(this),
        )
    }

    /** Account e-mail for the Settings row, or null on failure. */
    suspend fun fetchAccountName(): String? = withContext(Dispatchers.IO) {
        runCatching { call("userinfo")["email"]?.jsonPrimitive?.contentOrNull }.getOrNull()
    }

    // --- Write ops (source manager) -------------------------------------------

    /**
     * Upload bytes to `/Photomingo/<name>`; pCloud autorenames on collision
     * (`renameifexists`). Returns the new file's id (the listing id) so the caller can
     * record round-trip content hashes against it.
     */
    suspend fun upload(
        name: String,
        sizeBytes: Long,
        open: () -> InputStream,
    ): String = withContext(Dispatchers.IO) {
        require(sizeBytes <= MAX_UPLOAD_BYTES) { "File exceeds the 2 GB upload guard" }
        val folderId = ensureUploadFolder()
        val fileBody = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA
            override fun contentLength() = sizeBytes
            override fun writeTo(sink: BufferedSink) {
                open().source().use { sink.writeAll(it) }
            }
        }
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", name, fileBody)
            .build()
        val url = methodUrl("uploadfile")
            .addQueryParameter("folderid", folderId.toString())
            .addQueryParameter("filename", name)
            .addQueryParameter("nopartial", "1")
            .addQueryParameter("renameifexists", "1")
            .build()
        val response = execute(Request.Builder().url(url).post(multipart))
        val uploaded = response["metadata"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw IOException("pCloud upload: no metadata in response")
        uploaded["fileid"]?.jsonPrimitive?.longOrNull?.toString()
            ?: throw IOException("pCloud upload: no fileid in response")
    }

    /** Folder id of `/Photomingo`, creating it on first use. */
    private fun ensureUploadFolder(): Long {
        val meta = call("createfolderifnotexists", "folderid" to "0", "name" to UPLOAD_FOLDER)["metadata"]
            ?.jsonObject ?: throw IOException("pCloud: could not create $UPLOAD_FOLDER")
        return meta["folderid"]?.jsonPrimitive?.longOrNull
            ?: throw IOException("pCloud: $UPLOAD_FOLDER has no folderid")
    }

    /** Delete a file by id. pCloud keeps it in the account's Trash for a while. */
    suspend fun delete(id: String): Unit = withContext(Dispatchers.IO) {
        try {
            call("deletefile", "fileid" to id)
        } catch (e: PCloudApiException) {
            if (e.code != RESULT_NOT_FOUND) throw e // already gone: treat as success
        }
    }

    /** Stream a file's original bytes (by id) into [consume]; returns its result. */
    suspend fun <T> download(id: String, consume: (InputStream) -> T): T = withContext(Dispatchers.IO) {
        val url = fileLink(id)
        http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null) throw IOException("pCloud download HTTP ${resp.code}")
            consume(body.byteStream())
        }
    }

    /**
     * Signed, short-lived URL for a file's original bytes (`getfilelink`). The link
     * itself needs no auth header, so Coil's fetcher can GET it directly.
     */
    suspend fun fileLink(id: String): HttpUrl = withContext(Dispatchers.IO) {
        val json = call("getfilelink", "fileid" to id)
        val host = json["hosts"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
            ?: throw IOException("pCloud getfilelink: no hosts")
        val path = json["path"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("pCloud getfilelink: no path")
        "https://$host$path".toHttpUrl()
    }

    /**
     * Thumbnail bytes for [id] at [size] ("WxH", each side 16..2048 and divisible by
     * 4 or 5); [crop] fills the box. Returns null when pCloud cannot render one for
     * this file type (permanent — do not retry); throws on transport/auth errors.
     */
    suspend fun fetchThumbnail(id: String, size: String = "128x128", crop: Boolean = false): ByteArray? =
        withContext(Dispatchers.IO) {
            val url = methodUrl("getthumb")
                .addQueryParameter("fileid", id)
                .addQueryParameter("size", size)
                .apply { if (crop) addQueryParameter("crop", "1") }
                .build()
            http.newCall(authed(Request.Builder().url(url)).build()).execute().use { resp ->
                val body = resp.body ?: throw IOException("pCloud getthumb: empty response")
                if (!resp.isSuccessful) throw IOException("pCloud getthumb HTTP ${resp.code}")
                // Errors arrive as a 200 with a JSON envelope instead of image bytes.
                if (body.contentType()?.subtype?.contains("json") == true) {
                    val code = runCatching {
                        json.parseToJsonElement(body.string()).jsonObject["result"]?.jsonPrimitive?.intOrNull
                    }.getOrNull() ?: -1
                    if (code == RESULT_NO_THUMB) return@withContext null
                    throw PCloudApiException(code, "pCloud getthumb failed: result $code")
                }
                body.bytes()
            }
        }

    /** Best-effort server-side token invalidation, then drop credentials. */
    suspend fun disconnect(): Unit = withContext(Dispatchers.IO) {
        runCatching { call("logout") }
        tokenStore.clear(key)
    }

    // --- Transport --------------------------------------------------------------

    /** Run an API method with query [params]; returns the JSON envelope on `result == 0`. */
    private fun call(method: String, vararg params: Pair<String, String>): JsonObject {
        val url = methodUrl(method).apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        return execute(Request.Builder().url(url))
    }

    private fun execute(builder: Request.Builder): JsonObject {
        http.newCall(authed(builder).build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("pCloud HTTP ${resp.code}: ${text.take(200)}")
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }
                .getOrElse { throw IOException("pCloud: non-JSON response: ${text.take(200)}") }
            val result = obj["result"]?.jsonPrimitive?.intOrNull ?: -1
            if (result != 0) {
                val message = obj["error"]?.jsonPrimitive?.contentOrNull ?: "unknown error"
                android.util.Log.w("PhotoHub", "pCloud ${resp.request.url.encodedPath} -> result $result: $message")
                throw PCloudApiException(result, "pCloud: $message (result $result)")
            }
            return obj
        }
    }

    private fun authed(builder: Request.Builder): Request.Builder =
        builder.header("Authorization", "Bearer ${token()}")

    private fun methodUrl(method: String): HttpUrl.Builder =
        HttpUrl.Builder().scheme("https").host(apiHost()).addPathSegment(method)

    /** Non-zero `result` from the API; [code] is pCloud's error number. */
    class PCloudApiException(val code: Int, message: String) : IOException(message)

    // --- Helpers ----------------------------------------------------------------

    private fun isImage(m: Meta): Boolean =
        m.category == CATEGORY_IMAGE || m.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS

    private fun isVideo(m: Meta): Boolean =
        m.category == CATEGORY_VIDEO || m.name.substringAfterLast('.', "").lowercase() in VIDEO_EXTS

    /** pCloud dates are RFC 2822, e.g. "Thu, 19 Sep 2013 07:31:46 +0000". */
    private fun parseDate(value: String): Long? = runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()

    @Serializable
    private data class Meta(
        val name: String = "",
        val isfolder: Boolean = false,
        val fileid: Long? = null,
        val folderid: Long? = null,
        val size: Long? = null,
        val hash: ULong? = null, // uint64 in the API - overflows Long
        val category: Int? = null,
        val created: String? = null,
        val modified: String? = null,
        val contents: List<Meta>? = null,
    )

    companion object {
        const val UPLOAD_FOLDER = "Photomingo"

        /** Sanity guard; pCloud itself accepts far larger files. */
        const val MAX_UPLOAD_BYTES = 2L * 1024 * 1024 * 1024

        private const val CATEGORY_IMAGE = 1
        private const val CATEGORY_VIDEO = 2

        /** "Thumb can not be created from this file type." */
        private const val RESULT_NO_THUMB = 1014

        /** "File not found." */
        private const val RESULT_NOT_FOUND = 2009

        /** Undocumented "Invalid request." — what `recursive=1` draws on some folders. */
        private const val RESULT_INVALID_REQUEST = 1101

        /** Folder-listing requests per crawl before giving up. */
        private const val MAX_CRAWL_REQUESTS = 2_000

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp")
        private val VIDEO_EXTS = setOf("mp4", "mov", "avi", "mkv", "flv", "wmv", "webm", "m4v")
    }
}
