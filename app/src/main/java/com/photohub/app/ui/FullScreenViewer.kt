package com.photohub.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.dropbox.DropboxFullImage
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.onedrive.OneDriveFullImage
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.pcloud.PCloudFullImage
import com.photohub.app.connectors.webdav.WebDavConnector
import com.photohub.app.connectors.webdav.WebDavFullImage

/**
 * Full-screen pager over the gallery, rendered as an overlay in the main window (not a
 * Dialog) so WindowInsets report correctly. The black background is edge-to-edge; the
 * video and back button are inset by safeDrawing so the player controls clear the
 * system bars and rounded corners. Photos are fit-to-screen; videos play in ExoPlayer.
 */
@Composable
fun FullScreenViewer(
    items: List<GalleryPhoto>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onManage: (GalleryPhoto) -> Unit,
) {
    BackHandler(onBack = onDismiss)

    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)),
        pageCount = { items.size },
    )
    var infoVisible by rememberSaveable { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
            val item = items[page].item
            if (item.isVideo) {
                VideoPage(item = item, isActive = page == pagerState.currentPage)
            } else {
                PhotoPage(
                    item = item,
                    isActive = page == pagerState.currentPage,
                    onLongPress = { onManage(items[page]) },
                )
            }
        }

        IconButton(
            onClick = onDismiss,
            modifier = Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(8.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Close",
                tint = Color.White,
            )
        }

        IconButton(
            onClick = { infoVisible = true },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = "Info",
                tint = Color.White,
            )
        }

        if (infoVisible) {
            PhotoInfoSheet(
                photo = items[pagerState.currentPage],
                onDismiss = { infoVisible = false },
            )
        }
    }
}

/**
 * One zoomable photo. Local photos decode straight from their content:// URI; Dropbox
 * photos download the original via [DropboxFullImage], with the grid's 256px thumbnail
 * drawn underneath so something sharp-ish shows instantly while the original streams.
 * Decode is capped at [MAX_DECODE_PX] so panoramas can't blow past GPU texture limits.
 *
 * Gestures: pinch to zoom (1x–5x), double-tap to toggle 2.5x, one-finger pan while
 * zoomed, long-press to manage the photo's copies (same as the grid tile).
 * At 1x, single-finger drags are left unconsumed so the pager keeps paging.
 */
@Composable
private fun PhotoPage(item: PhotoItem, isActive: Boolean, onLongPress: () -> Unit) {
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    // Leaving the page resets the zoom, so coming back never starts zoomed in.
    LaunchedEffect(isActive) {
        if (!isActive) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    fun clamped(candidate: Offset, atScale: Float): Offset {
        val maxX = containerSize.width * (atScale - 1f) / 2f
        val maxY = containerSize.height * (atScale - 1f) / 2f
        return Offset(candidate.x.coerceIn(-maxX, maxX), candidate.y.coerceIn(-maxY, maxY))
    }

    val transform = Modifier.graphicsLayer {
        scaleX = scale
        scaleY = scale
        translationX = offset.x
        translationY = offset.y
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .pointerInput(item.id) {
                detectTapGestures(
                    onDoubleTap = { pos ->
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = DOUBLE_TAP_ZOOM
                            val center = Offset(size.width / 2f, size.height / 2f)
                            offset = clamped((center - pos) * DOUBLE_TAP_ZOOM, DOUBLE_TAP_ZOOM)
                        }
                    },
                    onLongPress = { onLongPress() },
                )
            }
            .pointerInput(item.id) {
                // Hand-rolled pinch/pan: Modifier.transformable would consume
                // single-finger drags even at 1x, which starves the pager of pages.
                // Intervene only for multi-finger pinches or while zoomed in.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var event: PointerEvent
                    do {
                        event = awaitPointerEvent()
                        val pinching = event.changes.count { it.pressed } > 1
                        if (pinching || scale > 1f) {
                            scale = (scale * event.calculateZoom()).coerceIn(1f, MAX_ZOOM)
                            offset = clamped(offset + event.calculatePan(), scale)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
    ) {
        if (item.source != LocalConnector.KEY) {
            // Cached grid thumbnail as an instant underlay for the streaming original.
            AsyncImage(
                model = item,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().then(transform),
                contentScale = ContentScale.Fit,
            )
        }
        val fullModel: Any = when (item.source) {
            LocalConnector.KEY -> Uri.parse(item.path)
            OneDriveAuth.KEY -> OneDriveFullImage(item)
            PCloudAuth.KEY -> PCloudFullImage(item)
            WebDavConnector.KEY -> WebDavFullImage(item)
            else -> DropboxFullImage(item)
        }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(fullModel)
                .size(MAX_DECODE_PX)
                .precision(Precision.INEXACT)
                .build(),
            contentDescription = item.name,
            modifier = Modifier.fillMaxSize().then(transform),
            contentScale = ContentScale.Fit,
        )
    }
}

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f
private const val MAX_DECODE_PX = 4096

@Composable
private fun VideoPage(item: PhotoItem, isActive: Boolean) {
    val context = LocalContext.current
    val exoPlayer = remember(item.id) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.parse(item.path)))
            prepare()
        }
    }

    LaunchedEffect(isActive) {
        exoPlayer.playWhenReady = isActive
        if (!isActive) exoPlayer.pause()
    }

    DisposableEffect(item.id) {
        onDispose { exoPlayer.release() }
    }

    // Inset so the ExoPlayer controls clear the system bars / rounded corners.
    AndroidView(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        factory = { ctx ->
            PlayerView(ctx).apply {
                player = exoPlayer
                useController = true
            }
        },
    )
}