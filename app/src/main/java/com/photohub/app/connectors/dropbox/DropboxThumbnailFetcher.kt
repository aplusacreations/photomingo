package com.photohub.app.connectors.dropbox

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
import com.photohub.app.data.TokenStore
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Coil integration for Dropbox thumbnails. Coil gives us the two things the manual
 * per-tile fetch lacked: a memory cache (no re-fetch while scrolling) and a disk cache
 * (instant on app relaunch). The stable cache key is the file's `content_hash`, so an
 * edited photo (new bytes → new hash) correctly misses the cache and re-fetches.
 */

/** Cache key that survives restarts and only changes when the file bytes change. */
class DropboxThumbnailKeyer : Keyer<PhotoItem> {
    override fun key(data: PhotoItem, options: Options): String? =
        if (data.source == DropboxAuth.KEY) cacheKey(data) else null
}

class DropboxThumbnailFetcher(
    private val item: PhotoItem,
    private val options: Options,
    private val tokens: DropboxTokenProvider,
    private val http: OkHttpClient,
    private val diskCache: DiskCache?,
) : Fetcher {

    @OptIn(ExperimentalCoilApi::class) // DiskCache read/write API
    override suspend fun fetch(): FetchResult {
        val key = cacheKey(item)

        // 1) Serve from disk if we already have it.
        diskCache?.openSnapshot(key)?.let { snapshot ->
            return SourceResult(
                source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                mimeType = MIME,
                dataSource = DataSource.DISK,
            )
        }

        // 2) Otherwise fetch a 256px thumbnail from Dropbox.
        val token = tokens.validAccessToken()
        val target = item.path ?: item.id
        val arg = """{"resource":{".tag":"path","path":"$target"},""" +
            """"format":"jpeg","size":"w256h256","mode":"strict"}"""
        val request = Request.Builder()
            .url("https://content.dropboxapi.com/2/files/get_thumbnail_v2")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Dropbox-API-Arg", arg)
            .post(ByteArray(0).toRequestBody(null))
            .build()

        val response = http.newCall(request).execute()
        val body = response.body
        if (!response.isSuccessful || body == null) {
            response.close()
            throw IOException("Dropbox thumbnail failed: HTTP ${response.code}")
        }

        // 3) Write through to disk, then serve from it. If disk is unavailable or a
        //    concurrent edit holds the slot, stream the bytes directly instead.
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
                        mimeType = MIME,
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
            mimeType = MIME,
            dataSource = DataSource.NETWORK,
        )
    }

    class Factory(
        tokenStore: TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<PhotoItem> {
        private val tokens = DropboxTokenProvider(tokenStore, http)

        override fun create(data: PhotoItem, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (data.source == DropboxAuth.KEY) {
                DropboxThumbnailFetcher(data, options, tokens, http, diskCache)
            } else {
                null
            }
    }
}

private const val MIME = "image/jpeg"

private fun cacheKey(item: PhotoItem): String = "dropbox:${item.contentHash ?: item.id}"
