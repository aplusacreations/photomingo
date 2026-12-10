package com.photohub.app

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.dropbox.DropboxFullImage
import com.photohub.app.connectors.dropbox.DropboxFullImageFetcher
import com.photohub.app.connectors.dropbox.DropboxFullImageKeyer
import com.photohub.app.connectors.dropbox.DropboxThumbnailFetcher
import com.photohub.app.connectors.dropbox.DropboxThumbnailKeyer
import com.photohub.app.connectors.onedrive.OneDriveFullImage
import com.photohub.app.connectors.onedrive.OneDriveFullImageFetcher
import com.photohub.app.connectors.onedrive.OneDriveFullImageKeyer
import com.photohub.app.connectors.onedrive.OneDriveThumbnailFetcher
import com.photohub.app.connectors.onedrive.OneDriveThumbnailKeyer
import com.photohub.app.connectors.pcloud.PCloudFullImage
import com.photohub.app.connectors.pcloud.PCloudFullImageFetcher
import com.photohub.app.connectors.pcloud.PCloudFullImageKeyer
import com.photohub.app.connectors.pcloud.PCloudThumbnailFetcher
import com.photohub.app.connectors.pcloud.PCloudThumbnailKeyer
import com.photohub.app.connectors.webdav.WebDavFullImage
import com.photohub.app.connectors.webdav.WebDavFullImageKeyer
import com.photohub.app.connectors.webdav.WebDavImageFetcher
import com.photohub.app.connectors.webdav.WebDavImageKeyer
import com.photohub.app.data.TokenStore
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

/**
 * Application entry point. Also builds the app-wide Coil [ImageLoader] so `AsyncImage`
 * gets memory + disk caching and our authenticated Dropbox thumbnail fetcher.
 */
class PhotoHubApp : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        val tokenStore = TokenStore(this)

        // All thumbnails hit content.dropboxapi.com; OkHttp's default of 5 requests
        // per host throttles first load, so raise it for a snappier initial fill.
        val http = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply {
                maxRequests = 24
                maxRequestsPerHost = 12
            })
            .build()

        val diskCache = DiskCache.Builder()
            .directory(cacheDir.resolve("thumbnail_cache").toOkioPath())
            // Holds 256px grid thumbnails plus original-size viewer downloads.
            .maxSizeBytes(512L * 1024 * 1024)
            .build()

        return ImageLoader.Builder(this)
            // Late-arriving thumbnails fade in over the grey placeholder instead
            // of popping; memory-cache hits still appear instantly (no fade).
            .crossfade(true)
            .components {
                add(DropboxThumbnailKeyer(), PhotoItem::class.java)
                add(
                    DropboxThumbnailFetcher.Factory(tokenStore, http, diskCache),
                    PhotoItem::class.java,
                )
                add(DropboxFullImageKeyer(), DropboxFullImage::class.java)
                add(
                    DropboxFullImageFetcher.Factory(tokenStore, http, diskCache),
                    DropboxFullImage::class.java,
                )
                add(OneDriveThumbnailKeyer(), PhotoItem::class.java)
                add(
                    OneDriveThumbnailFetcher.Factory(tokenStore, http, diskCache),
                    PhotoItem::class.java,
                )
                add(OneDriveFullImageKeyer(), OneDriveFullImage::class.java)
                add(
                    OneDriveFullImageFetcher.Factory(tokenStore, http, diskCache),
                    OneDriveFullImage::class.java,
                )
                add(PCloudThumbnailKeyer(), PhotoItem::class.java)
                add(
                    PCloudThumbnailFetcher.Factory(tokenStore, http, diskCache),
                    PhotoItem::class.java,
                )
                add(PCloudFullImageKeyer(), PCloudFullImage::class.java)
                add(
                    PCloudFullImageFetcher.Factory(tokenStore, http, diskCache),
                    PCloudFullImage::class.java,
                )
                // WebDAV has no thumbnail API: grid + viewer share one cached original.
                add(WebDavImageKeyer(), PhotoItem::class.java)
                add(
                    WebDavImageFetcher.Factory(tokenStore, http, diskCache),
                    PhotoItem::class.java,
                )
                add(WebDavFullImageKeyer(), WebDavFullImage::class.java)
                add(
                    WebDavImageFetcher.FullImageFactory(tokenStore, http, diskCache),
                    WebDavFullImage::class.java,
                )
                // Decode a frame from local video content:// URIs for thumbnails.
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache(diskCache)
            .build()
    }
}
