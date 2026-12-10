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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Coil model for the original bytes of a Dropbox photo, used by the full-screen
 * viewer. Distinct from [PhotoItem] so grid requests keep resolving to the cheap
 * 256px thumbnail while the viewer gets `files/download`.
 */
data class DropboxFullImage(val item: PhotoItem)

class DropboxFullImageKeyer : Keyer<DropboxFullImage> {
    override fun key(data: DropboxFullImage, options: Options): String? = cacheKey(data)
}

class DropboxFullImageFetcher(
    private val data: DropboxFullImage,
    private val options: Options,
    private val tokens: DropboxTokenProvider,
    private val http: OkHttpClient,
    private val diskCache: DiskCache?,
) : Fetcher {

    @OptIn(ExperimentalCoilApi::class) // DiskCache read/write API
    override suspend fun fetch(): FetchResult {
        val key = cacheKey(data)

        diskCache?.openSnapshot(key)?.let { snapshot ->
            return SourceResult(
                source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }

        // The file id is always ASCII, unlike the path — header values must be ASCII.
        val token = tokens.validAccessToken()
        val request = Request.Builder()
            .url("https://content.dropboxapi.com/2/files/download")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Dropbox-API-Arg", """{"path":"${data.item.id}"}""")
            .post(ByteArray(0).toRequestBody(null))
            .build()

        val response = http.newCall(request).execute()
        val body = response.body
        if (!response.isSuccessful || body == null) {
            response.close()
            throw IOException("Dropbox download failed: HTTP ${response.code}")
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
        tokenStore: com.photohub.app.data.TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<DropboxFullImage> {
        private val tokens = DropboxTokenProvider(tokenStore, http)

        override fun create(data: DropboxFullImage, options: Options, imageLoader: ImageLoader): Fetcher =
            DropboxFullImageFetcher(data, options, tokens, http, diskCache)
    }
}

private fun cacheKey(data: DropboxFullImage): String =
    com.photohub.app.connectors.fullImageCacheKey(data.item)
