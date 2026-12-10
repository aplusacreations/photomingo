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
import com.photohub.app.data.TokenStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Coil integration for OneDrive thumbnails via the Graph thumbnails API. Same shape as
 * [com.photohub.app.connectors.dropbox.DropboxThumbnailFetcher]: memory + disk cached,
 * keyed by the file's quickXorHash so edited bytes re-fetch.
 */

/** Cache key that survives restarts and only changes when the file bytes change. */
class OneDriveThumbnailKeyer : Keyer<PhotoItem> {
    override fun key(data: PhotoItem, options: Options): String? =
        if (data.source == OneDriveAuth.KEY) cacheKey(data) else null
}

class OneDriveThumbnailFetcher(
    private val item: PhotoItem,
    private val options: Options,
    private val tokens: OneDriveTokenProvider,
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

        // 2) Fetch a 256px crop from Graph. Custom sizes (c{w}x{h}_crop) are supported
        //    on personal OneDrive; fall back to the stock "medium" (176px) if a drive
        //    ever rejects the custom size.
        val token = tokens.validAccessToken()
        var response = thumbnailRequest(token, "c256x256_crop")
        if (!response.isSuccessful) {
            response.close()
            response = thumbnailRequest(token, "medium")
        }
        val body = response.body
        if (!response.isSuccessful || body == null) {
            response.close()
            throw IOException("OneDrive thumbnail failed: HTTP ${response.code}")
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

    private fun thumbnailRequest(token: String, size: String) =
        http.newCall(
            Request.Builder()
                .url("https://graph.microsoft.com/v1.0/me/drive/items/${item.id}/thumbnails/0/$size/content")
                .addHeader("Authorization", "Bearer $token")
                .build(),
        ).execute()

    class Factory(
        private val tokenStore: TokenStore,
        private val http: OkHttpClient,
        private val diskCache: DiskCache?,
    ) : Fetcher.Factory<PhotoItem> {
        private val tokens: OneDriveTokenProvider? =
            BuildConfig.ONEDRIVE_CLIENT_ID.takeIf { it.isNotBlank() }
                ?.let { OneDriveTokenProvider(tokenStore, http, it) }

        override fun create(data: PhotoItem, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (data.source == OneDriveAuth.KEY && tokens != null) {
                OneDriveThumbnailFetcher(data, options, tokens, http, diskCache)
            } else {
                null
            }
    }
}

private const val MIME = "image/jpeg"

private fun cacheKey(item: PhotoItem): String = "onedrive:${item.contentHash ?: item.id}"
