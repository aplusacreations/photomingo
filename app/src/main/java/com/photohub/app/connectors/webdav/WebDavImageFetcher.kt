package com.photohub.app.connectors.webdav

import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.disk.DiskCache
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.key.Keyer
import coil.request.Options
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.fullImageCacheKey
import com.photohub.app.data.TokenStore
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Coil integration for WebDAV. Unlike Dropbox/OneDrive there is no server thumbnail
 * API, so grid tiles and the full-screen viewer share ONE download of the original,
 * cached under the same [fullImageCacheKey] slot the other clouds use for viewer
 * bytes — the grid decode downsamples from it, the viewer reuses it, and the info
 * sheet's cached-EXIF read finds it. Fine on a LAN (the typical NAS case); a remote
 * server pays original-size downloads for thumbnails, which v1 accepts.
 */

/** Grid requests: PhotoItem keyed straight to the shared original-bytes slot. */
class WebDavImageKeyer : Keyer<PhotoItem> {
    override fun key(data: PhotoItem, options: Options): String? =
        if (data.source == WebDavConnector.KEY) fullImageCacheKey(data) else null
}

/** Viewer model, mirroring [com.photohub.app.connectors.onedrive.OneDriveFullImage]. */
data class WebDavFullImage(val item: PhotoItem)

class WebDavFullImageKeyer : Keyer<WebDavFullImage> {
    override fun key(data: WebDavFullImage, options: Options): String? =
        fullImageCacheKey(data.item)
}

class WebDavImageFetcher(
    private val item: PhotoItem,
    private val options: Options,
    private val tokenStore: TokenStore,
    private val http: OkHttpClient,
    private val diskCache: DiskCache?,
) : Fetcher {

    @OptIn(ExperimentalCoilApi::class) // DiskCache read/write API
    override suspend fun fetch(): FetchResult {
        val key = fullImageCacheKey(item)

        diskCache?.openSnapshot(key)?.let { snapshot ->
            return SourceResult(
                source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }

        val rawUrl = tokenStore.serverUrl(WebDavConnector.KEY)
            ?: throw IOException("WebDAV not connected")
        val base = WebDavConnector.normalizeBaseUrl(rawUrl)
            ?: throw IOException("WebDAV: bad base URL")
        val user = tokenStore.username(WebDavConnector.KEY).orEmpty()
        val pass = tokenStore.accessToken(WebDavConnector.KEY).orEmpty()
        val request = Request.Builder()
            .url("${base.scheme}://${base.host}:${base.port}${item.id}")
            .header("Authorization", Credentials.basic(user, pass, Charsets.UTF_8))
            .build()

        val response = http.newCall(request).execute()
        val body = response.body
        if (!response.isSuccessful || body == null) {
            response.close()
            throw IOException("WebDAV download failed: HTTP ${response.code}")
        }

        // Write through to disk, then serve from it; stream directly if disk is busy.
        val editor = diskCache?.openEditor(key)
        if (editor != null) {
            try {
                diskCache.fileSystem.write(editor.data) {
                    body.source().use { src -> writeAll(src) }
                }
                editor.commit()
                response.close()
                val snapshot = diskCache.openSnapshot(key)
                if (snapshot != null) {
                    return SourceResult(
                        source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                        mimeType = null,
                        dataSource = DataSource.NETWORK,
                    )
                }
            } catch (e: Exception) {
                editor.abort()
                response.close()
                throw e
            }
        }
        return SourceResult(
            source = ImageSource(body.source(), options.context),
            mimeType = null,
            dataSource = DataSource.NETWORK,
        )
    }

    /** Grid factory (PhotoItem). */
    class Factory(
        private val tokenStore: TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<PhotoItem> {
        override fun create(data: PhotoItem, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (data.source == WebDavConnector.KEY) {
                WebDavImageFetcher(data, options, tokenStore, http, diskCache)
            } else {
                null
            }
    }

    /** Viewer factory ([WebDavFullImage]) — same fetch, same cache slot. */
    class FullImageFactory(
        private val tokenStore: TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<WebDavFullImage> {
        override fun create(data: WebDavFullImage, options: Options, imageLoader: ImageLoader): Fetcher? =
            WebDavImageFetcher(data.item, options, tokenStore, http, diskCache)
    }
}
