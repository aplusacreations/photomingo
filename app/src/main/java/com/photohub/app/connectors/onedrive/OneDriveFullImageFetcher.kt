package com.photohub.app.connectors.onedrive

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
import com.photohub.app.BuildConfig
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.fullImageCacheKey
import com.photohub.app.data.TokenStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Coil model for the original bytes of a OneDrive photo, used by the full-screen
 * viewer. Distinct from [PhotoItem] so grid requests keep resolving to the cheap
 * 256px thumbnail while the viewer gets `/items/{id}/content`.
 */
data class OneDriveFullImage(val item: PhotoItem)

class OneDriveFullImageKeyer : Keyer<OneDriveFullImage> {
    override fun key(data: OneDriveFullImage, options: Options): String? =
        fullImageCacheKey(data.item)
}

class OneDriveFullImageFetcher(
    private val data: OneDriveFullImage,
    private val options: Options,
    private val tokens: OneDriveTokenProvider,
    private val http: OkHttpClient,
    private val diskCache: DiskCache?,
) : Fetcher {

    @OptIn(ExperimentalCoilApi::class) // DiskCache read/write API
    override suspend fun fetch(): FetchResult {
        val key = fullImageCacheKey(data.item)

        diskCache?.openSnapshot(key)?.let { snapshot ->
            return SourceResult(
                source = ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }

        val token = tokens.validAccessToken()
        val request = Request.Builder()
            .url("https://graph.microsoft.com/v1.0/me/drive/items/${data.item.id}/content")
            .addHeader("Authorization", "Bearer $token")
            .build()

        val response = http.newCall(request).execute()
        val body = response.body
        if (!response.isSuccessful || body == null) {
            response.close()
            throw IOException("OneDrive download failed: HTTP ${response.code}")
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
    ) : Fetcher.Factory<OneDriveFullImage> {
        private val tokens: OneDriveTokenProvider? =
            BuildConfig.ONEDRIVE_CLIENT_ID.takeIf { it.isNotBlank() }
                ?.let { OneDriveTokenProvider(tokenStore, http, it) }

        override fun create(data: OneDriveFullImage, options: Options, imageLoader: ImageLoader): Fetcher? =
            tokens?.let { OneDriveFullImageFetcher(data, options, it, http, diskCache) }
    }
}
