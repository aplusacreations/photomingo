package com.photohub.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import com.photohub.app.R
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.CONNECTOR_METADATA
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.getConnectorIcon
import com.photohub.app.connectors.getConnectorTitle
import com.photohub.app.connectors.googlephotos.GooglePhotosAuth
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.webdav.WebDavConnector
import com.photohub.app.data.DeviceTypes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    viewModel: GalleryViewModel,
    onConnectDropbox: () -> Unit,
    onGrantLocal: () -> Unit,
    onConnectOneDrive: () -> Unit = {},  // Optional for now; required when OneDrive is available
    onConnectGooglePhotos: () -> Unit = {},
    onConnectPCloud: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsState()
    val filter by viewModel.filter.collectAsState()
    val sort by viewModel.sort.collectAsState()
    val backup by viewModel.backup.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val manageCopies by viewModel.manageCopies.collectAsState()
    val duplicates by viewModel.duplicates.collectAsState()
    val bulkUpload by viewModel.bulkUpload.collectAsState()
    val webDavSetup by viewModel.webDavSetup.collectAsState()
    val tutorialVisible by viewModel.tutorial.collectAsState()
    var viewerIndex by rememberSaveable { mutableStateOf(-1) }

    // Removing a device copy needs the system trash-consent dialog (an IntentSender).
    val trashLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        viewModel.onTrashResult(result.resultCode == Activity.RESULT_OK)
    }
    val trashRequest by viewModel.trashRequest.collectAsState()
    LaunchedEffect(trashRequest) {
        trashRequest?.let { trashLauncher.launch(IntentSenderRequest.Builder(it).build()) }
    }

    // Google Photos picker: the session's URL opens in a Chrome Custom Tab that lives
    // in OUR task (a plain ACTION_VIEW lands in the browser's own task, which the app
    // can never dismiss). GooglePhotosImportWorker polls the session meanwhile and,
    // the moment the pick is done, relaunches MainActivity with CLEAR_TOP — popping
    // the tab so the user is back in the gallery without switching apps by hand.
    // "/autoclose" additionally asks Google's Done page to close itself (documented
    // Picker API suffix); the CLEAR_TOP relaunch is the guaranteed path either way.
    val context = LocalContext.current
    val pickerUri by viewModel.pickerUri.collectAsState()
    LaunchedEffect(pickerUri) {
        pickerUri?.let { uri ->
            try {
                CustomTabsIntent.Builder()
                    .setShowTitle(false)
                    .build()
                    .launchUrl(context, Uri.parse(uri.trimEnd('/') + "/autoclose"))
            } catch (e: ActivityNotFoundException) {
                viewModel.onAuthError("A web browser is required to pick photos.")
                viewModel.cancelGooglePhotosImport()
            }
            viewModel.consumePickerUri()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            TopAppBar(
                // The mascot instead of title text: the top bar is action-dense and
                // the app name adds nothing a logo doesn't.
                title = {
                    Image(
                        painter = painterResource(R.drawable.ic_photomingo_logo),
                        contentDescription = "Photomingo",
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape),
                    )
                },
                actions = {
                    if (state.hasAnySource) {
                        IconButton(onClick = viewModel::openFilter) {
                            Icon(Icons.Filled.Tune, contentDescription = "Filter")
                        }
                        IconButton(onClick = viewModel::openSort) {
                            Icon(Icons.Filled.SwapVert, contentDescription = "Sort")
                        }
                        IconButton(onClick = viewModel::openBackup) {
                            Icon(Icons.Filled.CloudSync, contentDescription = "Backup status")
                        }
                        IconButton(onClick = viewModel::refreshAll, enabled = !state.refreshing) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                        }
                    }
                    IconButton(onClick = viewModel::openSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Thin bar while a background refresh runs; cached photos stay visible.
            if (state.refreshing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            when {
                state.photos.isNotEmpty() ->
                    PhotoGrid(
                        cells = state.cells,
                        enabledBadges = state.enabledBadges,
                        onOpen = { viewerIndex = it },
                        onManage = viewModel::openManageCopies,
                    )

                !state.hasAnySource ->
                    ConnectPrompt(
                        message = state.error ?: "Add a photo source to get started.",
                        onConnectDropbox = onConnectDropbox,
                        onGrantLocal = onGrantLocal,
                        onShowTutorial = viewModel::openTutorial,
                    )

                !state.loaded || state.refreshing ->
                    CenterMessage("Loading photos…") { CircularProgressIndicator() }

                state.error != null ->
                    CenterMessage(state.error) {
                        Button(onClick = viewModel::refreshAll) { Text("Retry") }
                    }

                else ->
                    CenterMessage("No photos found.")
            }
        }
    }

    if (sort.visible) {
        SortDialog(
            state = sort,
            onToggle = viewModel::toggleSort,
            onDismiss = viewModel::dismissSort,
        )
    }

    if (manageCopies.visible) {
        ManageCopiesDialog(
            state = manageCopies,
            onToggle = viewModel::toggleCopy,
            onConfirmRemove = viewModel::confirmRemoveCopy,
            onCancelRemove = viewModel::cancelRemoveCopy,
            onReconnectDropbox = {
                viewModel.clearDropboxReauthFlag()
                onConnectDropbox()
            },
            onDismiss = viewModel::dismissManageCopies,
        )
    }

    if (filter.visible) {
        FilterDialog(
            state = filter,
            onToggleSource = viewModel::toggleSource,
            onToggleAlbum = viewModel::toggleAlbum,
            onApply = viewModel::applyFilter,
            onDismiss = viewModel::dismissFilter,
        )
    }

    if (backup.visible) {
        BackupDialog(
            state = backup,
            onSelect = viewModel::selectBackupOption,
            onDismiss = viewModel::dismissBackup,
        )
    }

    if (webDavSetup.visible) {
        WebDavSetupDialog(
            state = webDavSetup,
            onSubmit = viewModel::submitWebDavSetup,
            onDismiss = viewModel::dismissWebDavSetup,
        )
    }

        if (viewerIndex in state.photos.indices) {
            FullScreenViewer(
                items = state.photos,
                initialIndex = viewerIndex,
                onDismiss = { viewerIndex = -1 },
                onManage = viewModel::openManageCopies,
            )
        }

        if (settings.visible) {
            SettingsScreen(
                state = settings,
                onLogin = { key ->
                    when (key) {
                        DropboxAuth.KEY -> onConnectDropbox()
                        LocalConnector.KEY -> onGrantLocal()
                        OneDriveAuth.KEY -> onConnectOneDrive()
                        PCloudAuth.KEY -> onConnectPCloud()
                        // Not OAuth: a credentials form handled entirely in-app.
                        WebDavConnector.KEY -> viewModel.openWebDavSetup()
                    }
                },
                onLogout = { key ->
                    viewModel.logoutConnector(key)
                },
                onToggleBadge = viewModel::toggleBadge,
                onToggleDeviceRemoval = viewModel::toggleDeviceRemoval,
                onGooglePhotosImport = {
                    if (settings.googlePhotos.connected) {
                        viewModel.startGooglePhotosImport()
                    } else {
                        onConnectGooglePhotos()
                    }
                },
                onGooglePhotosCancel = viewModel::cancelGooglePhotosImport,
                onReviewDuplicates = viewModel::openDuplicatesReview,
                onBulkUpload = viewModel::openBulkUpload,
                onShowTutorial = viewModel::openTutorial,
                onBack = viewModel::dismissSettings,
            )
        }

        if (duplicates.visible) {
            DuplicatesScreen(
                state = duplicates,
                onToggleRow = viewModel::toggleDuplicateTarget,
                onApplyPreset = viewModel::applyDuplicatePreset,
                onRun = viewModel::runDuplicateCleanup,
                onCancel = viewModel::cancelDuplicateCleanup,
                onBack = viewModel::dismissDuplicatesReview,
            )
        }

        if (bulkUpload.visible) {
            BulkUploadScreen(
                state = bulkUpload,
                onToggleRow = viewModel::toggleBulkUploadRow,
                onSelectAll = viewModel::setBulkUploadSelectAll,
                onRun = viewModel::runBulkUpload,
                onCancel = viewModel::cancelBulkUpload,
                onBack = viewModel::dismissBulkUpload,
            )
        }

        // Last in the Box so it sits above everything, including Settings when the
        // tour is replayed from there (dismissing it returns to Settings).
        if (tutorialVisible) {
            TutorialScreen(onDone = viewModel::dismissTutorial)
        }
    }
}

@Composable
private fun PhotoGrid(
    cells: List<GridCell>,
    enabledBadges: Set<String>,
    onOpen: (Int) -> Unit,
    onManage: (GalleryPhoto) -> Unit,
) {
    val gridState = rememberLazyGridState()
    Box(modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(minSize = 110.dp),
            contentPadding = PaddingValues(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(
                items = cells,
                key = { cell ->
                    when (cell) {
                        is GridCell.Header -> cell.key
                        is GridCell.Photo -> cell.photo.item.source + ":" + cell.photo.item.id
                    }
                },
                span = { cell ->
                    if (cell is GridCell.Header) GridItemSpan(maxLineSpan) else GridItemSpan(1)
                },
                contentType = { cell ->
                    if (cell is GridCell.Header) "header" else "photo"
                },
            ) { cell ->
                when (cell) {
                    is GridCell.Header ->
                        Text(
                            text = cell.label,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 10.dp, top = 16.dp, bottom = 6.dp),
                        )

                    is GridCell.Photo ->
                        PhotoCell(
                            photo = cell.photo,
                            enabledBadges = enabledBadges,
                            onOpen = { onOpen(cell.index) },
                            onManage = { onManage(cell.photo) },
                        )
                }
            }
        }
        FastScrollbar(
            state = gridState,
            cells = cells,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight(),
        )
        ThumbnailPrefetcher(state = gridState, cells = cells)
    }
}

// How many photo cells beyond each viewport edge get their thumbnails warmed.
private const val PREFETCH_AHEAD = 48
private const val PREFETCH_BEHIND = 16

/**
 * Warms Coil's caches for thumbnails just outside the viewport once the scroll
 * position settles, so fast-scroll landings and the next fling start from cache
 * instead of a wall of grey placeholders. The settle delay keeps a thumb drag
 * from flooding the request queue with regions the user skipped past.
 */
@Composable
private fun ThumbnailPrefetcher(state: LazyGridState, cells: List<GridCell>) {
    val context = LocalContext.current
    LaunchedEffect(state, cells) {
        var pending: List<Disposable> = emptyList()
        snapshotFlow {
            state.firstVisibleItemIndex to (state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1)
        }
            .distinctUntilChanged()
            .collectLatest { (first, last) ->
                if (last < 0) return@collectLatest
                delay(150)
                // Photo cells are square; headers span the full width, so the
                // narrowest visible item gives the photo tile's pixel size.
                val tilePx = state.layoutInfo.visibleItemsInfo
                    .minOfOrNull { it.size.width } ?: return@collectLatest
                pending.forEach { it.dispose() }
                val indices = (last + 1..last + PREFETCH_AHEAD) + (first - PREFETCH_BEHIND until first)
                pending = indices.mapNotNull { i ->
                    val cell = cells.getOrNull(i) as? GridCell.Photo ?: return@mapNotNull null
                    context.imageLoader.enqueue(
                        ImageRequest.Builder(context)
                            .data(thumbnailModel(cell.photo.item))
                            .size(tilePx)
                            .build(),
                    )
                }
            }
    }
}

@OptIn(ExperimentalFoundationApi::class) // combinedClickable
@Composable
private fun PhotoCell(
    photo: GalleryPhoto,
    enabledBadges: Set<String>,
    onOpen: () -> Unit,
    onManage: () -> Unit,
) {
    val item = photo.item
    val model = thumbnailModel(item)
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .combinedClickable(
                onClick = onOpen,
                onLongClick = onManage,
            )
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        AsyncImage(
            model = model,
            contentDescription = item.name,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        if (item.isVideo) {
            Icon(
                imageVector = Icons.Filled.PlayCircle,
                contentDescription = "Video",
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(36.dp),
            )
        }
        SourceBadges(
            photo = photo,
            enabledBadges = enabledBadges,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp),
        )
    }
}

/**
 * Fast-scroll thumb pinned to the grid's right edge. It appears while the grid moves,
 * can be grabbed and dragged to jump anywhere, and shows the date of the section under
 * the thumb while dragging. Position maps linearly onto the grid's item range — close
 * enough even though header rows and photo rows have different heights.
 */
@Composable
private fun FastScrollbar(
    state: LazyGridState,
    cells: List<GridCell>,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }

    // Hidden entirely unless the content is several screens tall.
    val scrollable by remember {
        derivedStateOf {
            val info = state.layoutInfo
            info.totalItemsCount > info.visibleItemsInfo.size * 3
        }
    }
    val active = scrollable && (dragging || state.isScrollInProgress)
    val alpha by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = 250, delayMillis = if (active) 0 else 900),
        label = "fastScrollAlpha",
    )

    // (cell index, label) of each date header, for the drag bubble.
    val headers = remember(cells) {
        cells.mapIndexedNotNull { i, c -> (c as? GridCell.Header)?.let { i to it.label } }
    }

    val density = LocalDensity.current
    val thumbHeight = 56.dp
    val thumbHeightPx = with(density) { thumbHeight.toPx() }
    var trackHeightPx by remember { mutableIntStateOf(0) }

    val listFraction by remember {
        derivedStateOf {
            val info = state.layoutInfo
            val range = (info.totalItemsCount - info.visibleItemsInfo.size).coerceAtLeast(1)
            (state.firstVisibleItemIndex.toFloat() / range).coerceIn(0f, 1f)
        }
    }
    var dragFraction by remember { mutableStateOf(0f) }
    val thumbFraction = if (dragging) dragFraction else listFraction

    fun scrollToFraction(fraction: Float) {
        val info = state.layoutInfo
        val range = (info.totalItemsCount - info.visibleItemsInfo.size).coerceAtLeast(0)
        scope.launch { state.scrollToItem((fraction * range).roundToInt()) }
    }

    fun fractionAt(y: Float): Float =
        ((y - thumbHeightPx / 2) / (trackHeightPx - thumbHeightPx).coerceAtLeast(1f))
            .coerceIn(0f, 1f)

    // The root box is wide so the date bubble has room; only the narrow strip on the
    // right owns the drag gesture, so photo taps and grid scrolls pass through.
    Box(modifier = modifier.width(220.dp)) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(36.dp)
                .onSizeChanged { trackHeightPx = it.height }
                .then(
                    if (alpha > 0f) {
                        Modifier.pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { offset ->
                                    dragging = true
                                    dragFraction = fractionAt(offset.y)
                                    scrollToFraction(dragFraction)
                                },
                                onDragEnd = { dragging = false },
                                onDragCancel = { dragging = false },
                            ) { change, _ ->
                                change.consume()
                                dragFraction = fractionAt(change.position.y)
                                scrollToFraction(dragFraction)
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        )

        val thumbOffsetY = (thumbFraction * (trackHeightPx - thumbHeightPx))
            .roundToInt().coerceAtLeast(0)

        if (dragging && headers.isNotEmpty()) {
            val label = headers.labelFor(state.firstVisibleItemIndex)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset {
                        val bubbleHeightPx = 36.dp.roundToPx()
                        IntOffset(
                            x = -20.dp.roundToPx(),
                            y = thumbOffsetY + ((thumbHeightPx - bubbleHeightPx) / 2).roundToInt(),
                        )
                    }
                    .height(36.dp)
                    .background(
                        MaterialTheme.colorScheme.inverseSurface,
                        RoundedCornerShape(18.dp),
                    )
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(-4.dp.roundToPx(), thumbOffsetY) }
                .width(6.dp)
                .height(thumbHeight)
                .alpha(alpha)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(3.dp)),
        )
    }
}

/**
 * Coil model for a grid thumbnail. Local items are content:// URIs Coil loads
 * natively (video frames via VideoFrameDecoder); cloud items go through their
 * connector's thumbnail fetcher.
 */
internal fun thumbnailModel(item: PhotoItem): Any =
    if (item.source == LocalConnector.KEY) Uri.parse(item.path) else item

/** Label of the date section containing [cellIndex] (headers sorted by cell index). */
private fun List<Pair<Int, String>>.labelFor(cellIndex: Int): String {
    val i = binarySearchBy(cellIndex) { it.first }
    val at = if (i >= 0) i else (-i - 2).coerceAtLeast(0)
    return this[at].second
}

/** Small icons on a tile: which sources hold a copy, plus a camera mark for camera shots. */
@Composable
private fun SourceBadges(
    photo: GalleryPhoto,
    enabledBadges: Set<String>,
    modifier: Modifier = Modifier,
) {
    // Stable badge order: registry order (device first, then clouds), not group order.
    val metadataOrder = CONNECTOR_METADATA.keys.toList()
    val sourceKeys = photo.sources
        .filter { it in enabledBadges }
        .sortedBy { metadataOrder.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    val showGoogle = GooglePhotosAuth.KEY in enabledBadges && photo.inGooglePhotos
    val showCamera = BADGE_CAMERA in enabledBadges && photo.deviceType == DeviceTypes.CAMERA
    if (sourceKeys.isEmpty() && !showGoogle && !showCamera) return

    Row(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        sourceKeys.forEach { key ->
            Icon(
                imageVector = getConnectorIcon(key),
                contentDescription = getConnectorTitle(key),
                tint = Color.White,
                modifier = Modifier.size(12.dp),
            )
        }
        if (showGoogle) {
            Icon(
                imageVector = getConnectorIcon(GooglePhotosAuth.KEY),
                contentDescription = "In Google Photos",
                tint = Color.White,
                modifier = Modifier.size(12.dp),
            )
        }
        if (showCamera) {
            Icon(
                imageVector = Icons.Filled.PhotoCamera,
                contentDescription = "Camera photo",
                tint = Color.White,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun ConnectPrompt(
    message: String,
    onConnectDropbox: () -> Unit,
    onGrantLocal: () -> Unit,
    onShowTutorial: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = message,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 16.dp),
        )
        Button(onClick = onGrantLocal, modifier = Modifier.padding(bottom = 8.dp)) {
            Text("Allow photo access")
        }
        OutlinedButton(onClick = onConnectDropbox) {
            Text("Connect Dropbox")
        }
        TextButton(onClick = onShowTutorial, modifier = Modifier.padding(top = 16.dp)) {
            Text("How does Photomingo work?")
        }
    }
}

/**
 * Layered filter: sources at the top level (clouds, this device); the local album
 * selection nests under the device source and only shows while it's included.
 */
@Composable
private fun SortDialog(
    state: SortState,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sort") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                state.options.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(option.key) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = option.selected,
                            onCheckedChange = { onToggle(option.key) },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(option.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun BackupDialog(
    state: BackupState,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Backup status") },
        text = {
            Column {
                state.options.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(option.key) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = option.selected,
                            onClick = { onSelect(option.key) },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(option.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (state.options.isEmpty()) {
                    Text(
                        text = "Connect a cloud source to filter by backup status.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text(
                        text = "The filter's checked sources scope the question — e.g. " +
                            "check only OneDrive + \"Missing from Dropbox\" to see what's " +
                            "in OneDrive but not Dropbox. Videos are excluded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun FilterDialog(
    state: FilterState,
    onToggleSource: (String) -> Unit,
    onToggleAlbum: (String) -> Unit,
    onApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Filter") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = "Sources",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                state.sources.forEach { source ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleSource(source.key) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = source.included,
                            onCheckedChange = { onToggleSource(source.key) },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(source.title, style = MaterialTheme.typography.titleSmall)
                    }
                    if (source.key == LocalConnector.KEY && source.included) {
                        AlbumSubList(state, onToggleAlbum)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onApply) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AlbumSubList(state: FilterState, onToggleAlbum: (String) -> Unit) {
    if (state.loadingAlbums) {
        CircularProgressIndicator(
            modifier = Modifier
                .padding(start = 48.dp, top = 4.dp, bottom = 4.dp)
                .size(20.dp),
        )
        return
    }
    // Collapsed: the top albums (already sorted by count) plus anything checked —
    // an active selection must never be hidden. Expanded: everything.
    var expanded by rememberSaveable { mutableStateOf(false) }
    val shown = if (expanded) {
        state.albums
    } else {
        state.albums.filterIndexed { i, a -> i < COLLAPSED_ALBUM_COUNT || a.id in state.selectedAlbums }
    }
    // Show the folder path only for names shared by more than one album.
    val duplicated = state.albums.groupingBy { it.name }.eachCount()
    shown.forEach { album ->
        val showPath = (duplicated[album.name] ?: 0) > 1 && album.path.isNotBlank()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleAlbum(album.id) }
                .padding(start = 36.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = album.id in state.selectedAlbums,
                onCheckedChange = { onToggleAlbum(album.id) },
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("${album.name}  (${album.count})")
                if (showPath) {
                    Text(
                        text = album.path.trimEnd('/'),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    val hidden = state.albums.size - shown.size
    if (hidden > 0) {
        TextButton(
            onClick = { expanded = true },
            modifier = Modifier.padding(start = 36.dp),
        ) {
            Text("Show $hidden more")
        }
    } else if (expanded && state.albums.size > COLLAPSED_ALBUM_COUNT) {
        TextButton(
            onClick = { expanded = false },
            modifier = Modifier.padding(start = 36.dp),
        ) {
            Text("Show fewer")
        }
    }
}

private const val COLLAPSED_ALBUM_COUNT = 3

@Composable
private fun CenterMessage(
    message: String? = null,
    action: @Composable (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (message != null) {
            Text(
                text = message,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 16.dp),
            )
        }
        action?.invoke()
    }
}
