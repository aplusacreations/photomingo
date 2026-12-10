package com.photohub.app.connectors.pcloud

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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * Coil integration for pCloud, same shape as the OneDrive pair: grid tiles fetch a
 * 256px cropped `getthumb`, the viewer fetches the original via a `getfilelink`
 * URL. Both are memory + disk cached, keyed by pCloud's file `hash` so edited bytes
 * re-fetch.
 */

/** Cache key that survives restarts and only changes when the file bytes change. */
class PCloudThumbnailKeyer : Keyer<PhotoItem> {
    override fun key(data: PhotoItem, options: Options): String? =
        if (data.source == PCloudAuth.KEY) thumbCacheKey(data) else null
}

class PCloudThumbnailFetcher(
    private val item: PhotoItem,
    private val options: Options,
    private val connector: PCloudConnector,
    private val diskCache: DiskCache?,
) : Fetcher {

    @OptIn(ExperimentalCoilApi::class)
    override suspend fun fetch(): FetchResult {
        val key = thumbCacheKey(item)
        diskCache?.openSnapshot(key)?.let { snapshot ->
            return SourceResult(
                source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                mimeType = MIME,
                dataSource = DataSource.DISK,
            )
        }
        val bytes = connector.fetchThumbnail(item.id, size = "256x256", crop = true)
            ?: throw IOException("pCloud has no thumbnail for ${item.name}")
        return writeThrough(key, bytes, diskCache, options, MIME)
    }

    class Factory(
        private val tokenStore: TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<PhotoItem> {
        private val connector = PCloudConnector(tokenStore, http)

        override fun create(data: PhotoItem, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (data.source == PCloudAuth.KEY) PCloudThumbnailFetcher(data, options, connector, diskCache) else null
    }
}

/**
 * Coil model for the original bytes of a pCloud photo (full-screen viewer). Distinct
 * from [PhotoItem] so grid requests keep resolving to the cheap thumbnail.
 */
data class PCloudFullImage(val item: PhotoItem)

class PCloudFullImageKeyer : Keyer<PCloudFullImage> {
    override fun key(data: PCloudFullImage, options: Options): String? = fullImageCacheKey(data.item)
}

class PCloudFullImageFetcher(
    private val data: PCloudFullImage,
    private val options: Options,
    private val connector: PCloudConnector,
    private val http: OkHttpClient,
    private val diskCache: DiskCache?,
) : Fetcher {

    @OptIn(ExperimentalCoilApi::class)
    override suspend fun fetch(): FetchResult {
        val key = fullImageCacheKey(data.item)
        diskCache?.openSnapshot(key)?.let { snapshot ->
            return SourceResult(
                source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }
        val url = connector.fileLink(data.item.id)
        val response: Response = http.newCall(Request.Builder().url(url).build()).execute()
        val body = response.body
        if (!response.isSuccessful || body == null) {
            response.close()
            throw IOException("pCloud download failed: HTTP ${response.code}")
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

    class Factory(
        private val tokenStore: TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<PCloudFullImage> {
        private val connector = PCloudConnector(tokenStore, http)

        override fun create(data: PCloudFullImage, options: Options, imageLoader: ImageLoader): Fetcher =
            PCloudFullImageFetcher(data, options, connector, http, diskCache)
    }
}

private const val MIME = "image/jpeg"

private fun thumbCacheKey(item: PhotoItem): String = "pcloud:${item.contentHash ?: item.id}"

/** Store [bytes] under [key] in the disk cache and serve from it; fall back to memory. */
@OptIn(ExperimentalCoilApi::class)
private fun writeThrough(
    key: String,
    bytes: ByteArray,
    diskCache: DiskCache?,
    options: Options,
    mime: String,
): FetchResult {
    val editor = diskCache?.openEditor(key)
    if (editor != null) {
        try {
            diskCache.fileSystem.write(editor.data) { write(bytes) }
            editor.commit()
            val snapshot = diskCache.openSnapshot(key)
            if (snapshot != null) {
                return SourceResult(
                    source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                    mimeType = mime,
                    dataSource = DataSource.NETWORK,
                )
            }
        } catch (e: Exception) {
            editor.abort()
            throw e
        }
    }
    return SourceResult(
        source = ImageSource(okio.Buffer().write(bytes), options.context),
        mimeType = mime,
        dataSource = DataSource.NETWORK,
    )
}
