package com.photohub.app.connectors.webdav

import android.util.Xml
import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.filenameCaptureMillis
import com.photohub.app.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque

/**
 * Generic WebDAV connector (NAS boxes — Synology/QNAP/TrueNAS —, Nextcloud, or any
 * RFC 4918 server). Unlike the OAuth clouds there is no app registration: the user
 * enters a server URL + username + password in Settings, stored in [TokenStore]
 * (password in the encrypted access-token slot).
 *
 * Listing: one PROPFIND with `Depth: infinity` when the server allows it (wsgidav,
 * Nextcloud); servers that refuse deep PROPFIND (Apache mod_dav default, nginx)
 * get a breadth-first Depth-1 crawl instead.
 *
 * Content hashing: WebDAV exposes no usable content hash (ETags are server-private
 * — often mtime/inode based, and weak ones change without byte changes), so
 * [PhotoItem.contentHash] stays null. For copies the app itself uploads or downloads,
 * the caller records round-trip hashes (computed from the local bytes) in the
 * content_hash table under this connector's item id, giving them full byte identity;
 * files that arrived server-side by other means (NAS sync, desktop client) still ride
 * the time+size and dHash tiers. NAS libraries usually preserve file mtimes (SMB/rsync
 * copies), so getlastmodified is a usable time key; a filename timestamp wins when
 * present, same as OneDrive.
 */
class WebDavConnector(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
) : Connector {

    override val key: String = KEY

    /** Saved server config, or null when not set up. */
    data class Config(val baseUrl: HttpUrl, val username: String, val password: String)

    private fun config(): Config? {
        val raw = tokenStore.serverUrl(key) ?: return null
        val user = tokenStore.username(key) ?: return null
        val pass = tokenStore.accessToken(key) ?: return null
        val url = normalizeBaseUrl(raw) ?: return null
        return Config(url, user, pass)
    }

    override fun isConnected(): Boolean = config() != null

    override suspend fun listPhotos(): List<PhotoItem> = withContext(Dispatchers.IO) {
        val cfg = config() ?: return@withContext emptyList()
        val entries = try {
            propfind(cfg, cfg.baseUrl, DEPTH_INFINITY)
        } catch (e: DeepPropfindRefusedException) {
            android.util.Log.i("PhotoHub", "WebDAV: server refuses Depth infinity, crawling per folder")
            crawl(cfg)
        }
        val items = entries.filter { !it.isCollection && isImage(it.name) }.map { it.toPhotoItem() }
        android.util.Log.i("PhotoHub", "WebDAV: listed ${items.size} images")
        items.sortedByDescending { it.sortMillis }
    }

    /** Breadth-first Depth-1 crawl for servers that refuse deep PROPFIND. */
    private fun crawl(cfg: Config): List<DavEntry> {
        val out = ArrayList<DavEntry>()
        // Keys are entry-normalized paths (no trailing slash); seeding the base stops
        // its own echo in each Depth-1 response from re-queueing it (which would list
        // every root file twice).
        val visited = hashSetOf(cfg.baseUrl.encodedPath.removeSuffix("/"))
        val queue = ArrayDeque<HttpUrl>().apply { add(cfg.baseUrl) }
        var requests = 0
        while (queue.isNotEmpty()) {
            if (++requests > MAX_CRAWL_REQUESTS) {
                android.util.Log.w("PhotoHub", "WebDAV: crawl capped at $MAX_CRAWL_REQUESTS folders")
                break
            }
            val folder = queue.removeFirst()
            val entries = propfind(cfg, folder, "1")
            for (e in entries) {
                if (e.isCollection) {
                    if (visited.add(e.encodedPath)) {
                        // Trailing slash: collection PROPFINDs without it draw a 301
                        // from some servers, and OkHttp's redirect follow-up is not
                        // method-safe for PROPFIND.
                        resolve(cfg.baseUrl, e.encodedPath + "/")?.let { queue.add(it) }
                    }
                } else {
                    out.add(e)
                }
            }
        }
        return out
    }

    /** One PROPFIND request, parsed into flat entries. */
    private fun propfind(cfg: Config, url: HttpUrl, depth: String): List<DavEntry> {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", Credentials.basic(cfg.username, cfg.password, Charsets.UTF_8))
            .header("Depth", depth)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
            .build()
        http.newCall(request).execute().use { resp ->
            if (depth == DEPTH_INFINITY && resp.code in DEEP_REFUSAL_CODES) {
                throw DeepPropfindRefusedException()
            }
            val body = resp.body
            if (resp.code !in 200..299 || body == null) {
                throw IOException("WebDAV PROPFIND ${resp.code}: ${resp.body?.string()?.take(200).orEmpty()}")
            }
            return parseMultistatus(body.byteStream())
        }
    }

    /**
     * Quick credential/URL check for the Settings form: PROPFIND Depth 0 on the base.
     * Returns null on success, else a short human-readable problem description.
     */
    suspend fun testConnection(rawUrl: String, username: String, password: String): String? =
        withContext(Dispatchers.IO) {
            val url = normalizeBaseUrl(rawUrl)
                ?: return@withContext "Invalid URL — use http(s)://host[:port]/path"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", Credentials.basic(username, password, Charsets.UTF_8))
                .header("Depth", "0")
                .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
                .build()
            try {
                http.newCall(request).execute().use { resp ->
                    when {
                        resp.code in 200..299 -> null
                        resp.code == 401 -> "Wrong username or password (HTTP 401)"
                        resp.code == 404 -> "Path not found on the server (HTTP 404)"
                        resp.code == 405 -> "Not a WebDAV endpoint (HTTP 405 on PROPFIND)"
                        else -> "Server answered HTTP ${resp.code}"
                    }
                }
            } catch (e: Exception) {
                e.message ?: "Connection failed"
            }
        }

    // --- Write ops (source manager) -------------------------------------------

    /**
     * Upload bytes to `<base>/Photomingo/<name>`. `If-None-Match: *` makes an existing
     * name fail with 412, which retries with a " (1)" suffix (autorename, same
     * behavior as the other clouds). Returns the uploaded file's server-encoded path —
     * the same string a PROPFIND listing reports as the item id — so the caller can
     * record round-trip content hashes against it (WebDAV gives no server hash).
     */
    suspend fun upload(
        name: String,
        sizeBytes: Long,
        open: () -> InputStream,
    ): String = withContext(Dispatchers.IO) {
        require(sizeBytes <= MAX_UPLOAD_BYTES) { "File exceeds the 500 MB upload guard" }
        val cfg = config() ?: throw IOException("WebDAV not connected")
        ensureUploadFolder(cfg)

        val body = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA
            override fun contentLength() = sizeBytes
            override fun writeTo(sink: BufferedSink) {
                open().source().use { sink.writeAll(it) }
            }
        }
        val target = cfg.baseUrl.newBuilder()
            .addPathSegment(UPLOAD_FOLDER)
            .addPathSegment(name)
            .build()
        val request = Request.Builder()
            .url(target)
            .header("Authorization", Credentials.basic(cfg.username, cfg.password, Charsets.UTF_8))
            .header("If-None-Match", "*")
            .put(body)
            .build()
        http.newCall(request).execute().use { resp ->
            when {
                resp.code in 200..299 -> target.encodedPath
                resp.code == 412 -> {
                    val withoutExt = name.substringBeforeLast('.')
                    val ext = name.substringAfterLast('.', "")
                    val newName = if (ext.isEmpty()) "$withoutExt (1)" else "$withoutExt (1).$ext"
                    upload(newName, sizeBytes, open)
                }
                else -> throw IOException("WebDAV upload ${resp.code}: ${resp.body?.string()?.take(200).orEmpty()}")
            }
        }
    }

    /** MKCOL the upload folder; 405 = already exists, which is fine. */
    private fun ensureUploadFolder(cfg: Config) {
        val folder = cfg.baseUrl.newBuilder().addPathSegment(UPLOAD_FOLDER).build()
        val request = Request.Builder()
            .url(folder)
            .header("Authorization", Credentials.basic(cfg.username, cfg.password, Charsets.UTF_8))
            .method("MKCOL", null)
            .build()
        http.newCall(request).execute().use { resp ->
            if (resp.code !in 200..299 && resp.code != 405) {
                throw IOException("WebDAV MKCOL ${resp.code}: ${resp.body?.string()?.take(200).orEmpty()}")
            }
        }
    }

    /** Delete a file by item id (its server-encoded path). Hard delete — WebDAV has no trash. */
    suspend fun delete(id: String): Unit = withContext(Dispatchers.IO) {
        val cfg = config() ?: throw IOException("WebDAV not connected")
        val target = resolve(cfg.baseUrl, id) ?: throw IOException("WebDAV: bad path $id")
        val request = Request.Builder()
            .url(target)
            .header("Authorization", Credentials.basic(cfg.username, cfg.password, Charsets.UTF_8))
            .delete()
            .build()
        http.newCall(request).execute().use { resp ->
            if (resp.code !in 200..299 && resp.code != 404) {
                throw IOException("WebDAV delete ${resp.code}: ${resp.body?.string()?.take(200).orEmpty()}")
            }
        }
    }

    /** Stream a file's original bytes (by id) into [consume]; returns its result. */
    suspend fun <T> download(id: String, consume: (InputStream) -> T): T = withContext(Dispatchers.IO) {
        val cfg = config() ?: throw IOException("WebDAV not connected")
        val target = resolve(cfg.baseUrl, id) ?: throw IOException("WebDAV: bad path $id")
        val request = Request.Builder()
            .url(target)
            .header("Authorization", Credentials.basic(cfg.username, cfg.password, Charsets.UTF_8))
            .build()
        http.newCall(request).execute().use { resp ->
            val body = resp.body
            if (resp.code !in 200..299 || body == null) {
                throw IOException("WebDAV download ${resp.code}")
            }
            consume(body.byteStream())
        }
    }

    /** Display name for the settings row: user@host. */
    fun accountLabel(): String? = config()?.let { "${it.username}@${it.baseUrl.host}" }

    /** Drop saved credentials (nothing to revoke server-side — it's just basic auth). */
    fun disconnect() = tokenStore.clear(key)

    // --- Multistatus parsing ----------------------------------------------------

    private data class DavEntry(
        /** Server-encoded path, e.g. "/dav/Photos/IMG%20001.jpg" — doubles as the item id. */
        val encodedPath: String,
        val name: String,
        val isCollection: Boolean,
        val sizeBytes: Long?,
        val modifiedMillis: Long?,
    )

    /** Namespace-aware streaming parse of a 207 multistatus body. */
    private fun parseMultistatus(stream: InputStream): List<DavEntry> {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(stream, null)
        }
        val out = ArrayList<DavEntry>()
        var href: String? = null
        var isCollection = false
        var size: Long? = null
        var modified: Long? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> if (parser.namespace == DAV_NS) {
                    when (parser.name) {
                        "response" -> { href = null; isCollection = false; size = null; modified = null }
                        "href" -> href = parser.nextText()
                        "collection" -> isCollection = true
                        "getcontentlength" -> size = parser.nextText().trim().toLongOrNull()
                        "getlastmodified" -> modified = parseHttpDate(parser.nextText().trim())
                    }
                }
                XmlPullParser.END_TAG ->
                    if (parser.namespace == DAV_NS && parser.name == "response" && href != null) {
                        toEntry(href, isCollection, size, modified)?.let(out::add)
                    }
            }
            event = parser.next()
        }
        return out
    }

    private fun toEntry(href: String, isCollection: Boolean, size: Long?, modified: Long?): DavEntry? {
        // href may be an absolute URI (RFC allows both); keep only the encoded path.
        val encodedPath = when {
            href.startsWith("http://") || href.startsWith("https://") ->
                href.toHttpUrlOrNull()?.encodedPath ?: return null
            href.startsWith("/") -> href
            else -> return null
        }.removeSuffix("/").ifEmpty { return null }
        val name = URLDecoder.decode(encodedPath.substringAfterLast('/'), "UTF-8")
        return DavEntry(encodedPath, name, isCollection, size, modified)
    }

    private fun DavEntry.toPhotoItem(): PhotoItem = PhotoItem(
        id = encodedPath,
        name = name,
        path = URLDecoder.decode(encodedPath, "UTF-8"),
        source = key,
        sizeBytes = sizeBytes,
        contentHash = null, // no comparable hash over WebDAV; see class doc
        capturedAtMillis = null,
        // NAS mtimes usually survive copies, so getlastmodified is a usable
        // grouping/sort key; a filename timestamp is the capture time and wins.
        sortMillis = filenameCaptureMillis(name) ?: modifiedMillis ?: 0L,
        isVideo = false, // images-only listing, same as the other clouds
    )

    /** Build a request URL from the base's origin plus a server-encoded path. */
    private fun resolve(base: HttpUrl, encodedPath: String): HttpUrl? =
        "${base.scheme}://${base.host}:${base.port}$encodedPath".toHttpUrlOrNull()

    private fun isImage(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS

    private fun parseHttpDate(value: String): Long? = runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()

    private class DeepPropfindRefusedException : IOException("Depth: infinity refused")

    companion object {
        const val KEY = "webdav"

        /** Folder our uploads land in, mirroring /Photomingo on the other clouds. */
        const val UPLOAD_FOLDER = "Photomingo"

        /** Sanity guard; WebDAV itself has no protocol limit for a single PUT. */
        const val MAX_UPLOAD_BYTES = 500L * 1024 * 1024

        private const val DEPTH_INFINITY = "infinity"

        /** How servers refuse deep PROPFIND: mod_dav 403, sabre/dav 400/507, others 501. */
        private val DEEP_REFUSAL_CODES = setOf(400, 403, 501, 507)

        private const val MAX_CRAWL_REQUESTS = 2_000

        private const val DAV_NS = "DAV:"

        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>
        """.trimIndent()

        private val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp")

        /** Normalize a user-typed URL: require http(s), force a trailing slash on the path. */
        fun normalizeBaseUrl(raw: String): HttpUrl? {
            val trimmed = raw.trim().ifEmpty { return null }
            val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://$trimmed" // bare host: assume TLS; the user can type http:// explicitly
            }
            val url = withScheme.toHttpUrlOrNull() ?: return null
            return if (url.encodedPath.endsWith("/")) url else url.newBuilder()
                .encodedPath(url.encodedPath + "/").build()
        }
    }
}
