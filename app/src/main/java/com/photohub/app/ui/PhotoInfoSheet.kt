package com.photohub.app.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.location.Geocoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.fullImageCacheKey
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.webdav.WebDavConnector
import com.photohub.app.data.classifyDeviceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Bottom info panel for the viewer: general fields from the index plus EXIF read from
 * the photo bytes — local photos straight from their content:// URI, Dropbox photos
 * from the full image the viewer just cached on disk (no extra network). Rendered as
 * an in-window overlay, not a Dialog/ModalBottomSheet (the WindowInsets gotcha).
 *
 * No scrim: the panel only covers the bottom of the screen, so the pager above stays
 * fully interactive — the sheet stays open while paging and reloads per photo (rows
 * are keyed on the photo id). Dismiss via the close button or back.
 */
@Composable
fun PhotoInfoSheet(photo: GalleryPhoto, onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    val context = LocalContext.current
    var rows by remember(photo.item.id) { mutableStateOf<List<InfoRow>?>(null) }
    LaunchedEffect(photo.item.id) {
        rows = withContext(Dispatchers.IO) { loadPhotoInfo(context, photo) }
    }

    // The root Box has no background or pointer handling of its own, so gestures over
    // the photo area pass through to the pager beneath.
    Box(modifier = Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                // Swallow taps so touching the panel doesn't fall through to the pager.
                .pointerInput(Unit) { detectTapGestures { } },
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        ) {
            Column(
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 20.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Info",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(imageVector = Icons.Filled.Close, contentDescription = "Close")
                    }
                }
                val current = rows
                if (current == null) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(16.dp),
                    )
                } else {
                    current.forEach { row ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(
                                text = row.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(110.dp),
                            )
                            Text(text = row.value, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

private data class InfoRow(val label: String, val value: String)

// --- Metadata assembly (runs on Dispatchers.IO) -------------------------------

private fun loadPhotoInfo(context: Context, photo: GalleryPhoto): List<InfoRow> {
    val item = photo.item
    val rows = mutableListOf<InfoRow>()

    rows += InfoRow("Name", item.name.ifBlank { "—" })
    (item.capturedAtMillis ?: item.sortMillis.takeIf { it > 0 })?.let {
        rows += InfoRow("Taken", DATE_FORMAT.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())))
    }
    item.sizeBytes?.let { rows += InfoRow("File size", formatBytes(it)) }
    rows += InfoRow("Sources", photo.sources.joinToString(", ") { sourceName(it) })
    if (item.source == DropboxAuth.KEY) {
        item.path?.let { rows += InfoRow("Dropbox path", it) }
    }

    if (item.isVideo) {
        rows += videoRows(context, item)
    } else {
        dimensions(context, item)?.let { (w, h) ->
            rows += InfoRow("Dimensions", "$w × $h  (${megapixels(w, h)} MP)")
        }
        rows += exifRows(context, item)
    }
    return rows
}

private fun sourceName(key: String): String = when (key) {
    LocalConnector.KEY -> "This device"
    DropboxAuth.KEY -> "Dropbox"
    OneDriveAuth.KEY -> "OneDrive"
    PCloudAuth.KEY -> "pCloud"
    WebDavConnector.KEY -> "WebDAV"
    else -> key
}

private fun exifRows(context: Context, item: PhotoItem): List<InfoRow> {
    val exif = runCatching { withImageBytes(context, item) { ExifInterface(it) } }.getOrNull()
        ?: return emptyList()
    val out = mutableListOf<InfoRow>()

    val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim()
    val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim()
    listOfNotNull(make, model).joinToString(" ").ifBlank { null }?.let {
        out += InfoRow("Camera", it)
        classifyDeviceType(make, model)?.let { type -> out += InfoRow("Device type", type) }
    }

    val fNumber = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
    val exposure = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
    val iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
    val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
    val shot = buildList {
        if (fNumber > 0) add("f/${trimZero(fNumber)}")
        if (exposure > 0) add(formatExposure(exposure))
        if (iso > 0) add("ISO $iso")
        if (focal > 0) add("${trimZero(focal)} mm")
    }
    if (shot.isNotEmpty()) out += InfoRow("Shot", shot.joinToString("  ·  "))

    exif.latLong?.let { (lat, lon) ->
        out += InfoRow("Location", formatLocation(context, lat, lon))
    }
    return out
}

/**
 * Reverse-geocode to "City, State" (falling back through county/country), or raw
 * coordinates when geocoding is unavailable (no network, no geocoder on device).
 */
@Suppress("DEPRECATION") // synchronous getFromLocation: fine here, we're on Dispatchers.IO
private fun formatLocation(context: Context, lat: Double, lon: Double): String {
    val address = runCatching {
        if (Geocoder.isPresent()) Geocoder(context).getFromLocation(lat, lon, 1)?.firstOrNull() else null
    }.getOrNull() ?: return String.format(Locale.US, "%.5f, %.5f", lat, lon)

    val city = address.locality ?: address.subAdminArea
    val region = address.adminArea ?: address.countryName
    return listOfNotNull(city, region).distinct().joinToString(", ")
        .ifBlank { String.format(Locale.US, "%.5f, %.5f", lat, lon) }
}

private fun videoRows(context: Context, item: PhotoItem): List<InfoRow> {
    if (item.source != LocalConnector.KEY) return emptyList()
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, Uri.parse(item.path))
        val out = mutableListOf<InfoRow>()
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.let { out += InfoRow("Duration", formatDuration(it)) }
        val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
        val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
        if (w != null && h != null) out += InfoRow("Dimensions", "$w × $h")
        out
    } catch (_: Exception) {
        emptyList()
    } finally {
        retriever.release()
    }
}

/** Pixel dimensions from a bounds-only decode (EXIF dimension tags are unreliable). */
private fun dimensions(context: Context, item: PhotoItem): Pair<Int, Int>? =
    runCatching {
        withImageBytes(context, item) { stream ->
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(stream, null, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }
    }.getOrNull()

/**
 * Open the photo's bytes: local items via their content:// URI, cloud items from the
 * viewer's disk-cached original (null when it hasn't finished downloading yet).
 */
@OptIn(ExperimentalCoilApi::class)
private fun <T> withImageBytes(context: Context, item: PhotoItem, block: (InputStream) -> T): T? =
    if (item.source == LocalConnector.KEY) {
        // setRequireOriginal (permission permitting): plain MediaStore streams have
        // GPS EXIF redacted, so the sheet's location row would always be empty.
        val uri = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            context.checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            android.provider.MediaStore.setRequireOriginal(Uri.parse(item.path))
        } else {
            Uri.parse(item.path)
        }
        context.contentResolver.openInputStream(uri)?.use(block)
    } else {
        context.imageLoader.diskCache?.openSnapshot(fullImageCacheKey(item))?.use { snap ->
            snap.data.toFile().inputStream().use(block)
        }
    }

// --- Formatting ----------------------------------------------------------------

private val DATE_FORMAT = DateTimeFormatter.ofPattern("MMM d, yyyy  h:mm a")

/** Shared with GalleryViewModel's duplicate-cleanup summaries and DuplicatesScreen. */
internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
}

private fun formatExposure(seconds: Double): String =
    if (seconds >= 1.0) "${trimZero(seconds)} s" else "1/${(1.0 / seconds).roundToInt()} s"

private fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}

private fun megapixels(w: Int, h: Int): String = trimZero(w * h / 1_000_000.0)

private fun trimZero(value: Double): String {
    val rounded = (value * 10).roundToInt() / 10.0
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
}
