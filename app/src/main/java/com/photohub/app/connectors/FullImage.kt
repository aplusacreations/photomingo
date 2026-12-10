package com.photohub.app.connectors

/**
 * Disk-cache key of a cloud photo's original bytes, shared by the full-image fetchers
 * and the info sheet's cached-EXIF read. For Dropbox this yields the same
 * "dropbox-full:<hash>" keys as before the multi-source refactor, so existing cache
 * entries stay valid.
 */
fun fullImageCacheKey(item: PhotoItem): String =
    "${item.source}-full:${item.contentHash ?: item.id}"
