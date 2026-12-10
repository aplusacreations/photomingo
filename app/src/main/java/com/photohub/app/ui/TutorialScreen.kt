package com.photohub.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.photohub.app.R
import com.photohub.app.connectors.CONNECTOR_METADATA
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.getConnectorIcon
import com.photohub.app.connectors.googlephotos.GooglePhotosAuth
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import kotlinx.coroutines.launch

/**
 * Guided tour of the app: a handful of swipeable pages, each an illustration built
 * from the same icons the real UI uses (so it never drifts from the actual look) plus
 * a short explanation. Shown once on first launch and replayable from Settings.
 *
 * Main-window overlay, not a Dialog, so window insets report correctly (see the
 * viewer-insets gotcha). [onDone] fires for Skip, the final button, and Back alike.
 */
@Composable
fun TutorialScreen(onDone: () -> Unit) {
    BackHandler(onBack = onDone)

    val pages = tutorialPages
    val pagerState = rememberPagerState(pageCount = { pages.size })
    val scope = rememberCoroutineScope()
    val current = pagerState.currentPage
    val isLast = current == pages.lastIndex

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .height(48.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isLast) {
                    TextButton(onClick = onDone) { Text("Skip") }
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { page ->
                TutorialPageContent(pages[page], isLast = page == pages.lastIndex)
            }

            PageDots(count = pages.size, current = current)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (current > 0) {
                    TextButton(
                        onClick = { scope.launch { pagerState.animateScrollToPage(current - 1) } },
                    ) {
                        Text("Back")
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                Button(
                    onClick = {
                        if (isLast) onDone()
                        else scope.launch { pagerState.animateScrollToPage(current + 1) }
                    },
                ) {
                    Text(if (isLast) "Get started" else "Next")
                }
            }
        }
    }
}

private class TutorialPage(
    val title: String,
    val body: String,
    val illustration: @Composable () -> Unit,
)

private val tutorialPages: List<TutorialPage> = listOf(
    TutorialPage(
        title = "One gallery. All your photos.",
        body = "Photomingo shows the photos on this phone and in your cloud accounts as " +
            "a single timeline. Everything is indexed on your device. There is no " +
            "Photomingo server, and nothing is uploaded unless you ask.",
        illustration = { WelcomeArt() },
    ),
    TutorialPage(
        title = "Connect your clouds",
        body = "Open Settings (the gear icon) and log in to Dropbox, OneDrive, pCloud or " +
            "a WebDAV server. The first index of a large library takes a few minutes " +
            "and runs in the background.",
        illustration = { ConnectArt() },
    ),
    TutorialPage(
        title = "Google Photos works differently",
        body = "Google no longer lets apps read a whole Google Photos library, so it " +
            "cannot appear in the timeline. Instead, Photomingo imports in batches: tap " +
            "Import in Settings, pick photos in Google's picker, and they are copied to " +
            "this device, skipping any you already have. Imported photos get a Google " +
            "Photos badge and can then be backed up to any cloud. Repeat as often as " +
            "you like.",
        illustration = { GooglePhotosArt() },
    ),
    TutorialPage(
        title = "Badges show where each photo lives",
        body = "Identical copies are merged into one thumbnail. The small icons in its " +
            "corner list every place that photo is stored, so you can tell at a glance " +
            "what is backed up.",
        illustration = { BadgesArt() },
    ),
    TutorialPage(
        title = "Long-press to manage copies",
        body = "Long-press any photo, in the grid or the full-screen viewer, to see where " +
            "it is stored. Check a source to upload a copy there; uncheck one to remove " +
            "it. A copy is only removed once an identical one is confirmed elsewhere. " +
            "Removing photos from this device stays off until you turn it on in Settings.",
        illustration = { LongPressArt() },
    ),
    TutorialPage(
        title = "Filter, sort and find gaps",
        body = "Filter narrows the timeline by source or folder. Sort orders it by date, " +
            "name or camera type. Backup status shows only the photos missing from a " +
            "cloud. Refresh re-scans every source.",
        illustration = { ToolbarArt() },
    ),
    TutorialPage(
        title = "Clean up and back up in bulk",
        body = "In Settings, Review Duplicates lists every photo stored in more than one " +
            "place and lets you pick where each copy stays. The Upload rows back up " +
            "everything a cloud is missing in one go.",
        illustration = { BulkArt() },
    ),
)

@Composable
private fun TutorialPageContent(page: TutorialPage, isLast: Boolean) = BoxWithConstraints {
    // A fixed art height keeps the title on the same baseline across pages, but on a
    // short viewport (landscape phone) it would push the text below the fold — there
    // the art wraps its content and the whole page scrolls instead.
    val fixedArtHeight = maxHeight >= 480.dp
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fixedArtHeight) Modifier.height(280.dp) else Modifier.padding(top = 8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            page.illustration()
        }
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = page.title,
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 480.dp),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = page.body,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 480.dp),
        )
        if (isLast) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "You can replay this tour any time from Settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun PageDots(count: Int, current: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        repeat(count) { i ->
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (i == current) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
            )
        }
    }
}

// --- Illustrations ----------------------------------------------------------------
//
// Everything below is decorative: Checkbox/RadioButton get onClick = null so they
// draw in their normal colors without reacting to touch.

/** Fixed "photo" gradients for mock tiles — they stand in for pictures, not for theme. */
private val tileSky = listOf(Color(0xFF64B5F6), Color(0xFFFFF59D))
private val tileForest = listOf(Color(0xFF1B5E20), Color(0xFF81C784))
private val tileSunset = listOf(Color(0xFFFF7043), Color(0xFFAB47BC))
private val tileSnow = listOf(Color(0xFF90A4AE), Color(0xFFECEFF1))

@Composable
private fun WelcomeArt() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Image(
            painter = painterResource(R.drawable.ic_photomingo_logo),
            contentDescription = null,
            modifier = Modifier
                .size(112.dp)
                .clip(CircleShape),
        )
        Spacer(modifier = Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CONNECTOR_METADATA.keys
                .filter { it != GooglePhotosAuth.KEY }
                .forEach { key -> IconDisc(getConnectorIcon(key)) }
        }
    }
}

@Composable
private fun IconDisc(icon: ImageVector, size: Dp = 44.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

@Composable
private fun ConnectArt() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.widthIn(max = 360.dp),
    ) {
        IconDisc(Icons.Filled.Settings, size = 56.dp)
        Spacer(modifier = Modifier.height(16.dp))
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                MockConnectorRow(LocalConnector.KEY, connected = true)
                MockConnectorRow(DropboxAuth.KEY, connected = false)
                MockConnectorRow(OneDriveAuth.KEY, connected = false)
            }
        }
    }
}

@Composable
private fun MockConnectorRow(key: String, connected: Boolean) {
    val meta = CONNECTOR_METADATA.getValue(key)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = meta.icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(meta.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = if (connected) "Connected" else "Not connected",
                style = MaterialTheme.typography.bodySmall,
                color = if (connected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!connected) MockButton(meta.loginLabel)
    }
}

@Composable
private fun GooglePhotosArt() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.widthIn(max = 360.dp),
    ) {
        // The real Settings row, so the user recognises it: title, status, Import button.
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                MockConnectorRow(GooglePhotosAuth.KEY, connected = false)
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        MockStep(1, "Tap Import and sign in to Google")
        MockStep(2, "Pick photos in Google's own picker")
        MockStep(3, "They are copied to this device")
    }
}

@Composable
private fun MockStep(number: Int, text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A button-shaped label (not a real Button: the illustration must stay inert). */
@Composable
private fun MockButton(label: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.primary)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

@Composable
private fun BadgesArt() {
    val device = getConnectorIcon(LocalConnector.KEY)
    val dropbox = getConnectorIcon(DropboxAuth.KEY)
    val onedrive = getConnectorIcon(OneDriveAuth.KEY)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MockTile(tileSky, listOf(device, dropbox, onedrive))
            MockTile(tileForest, listOf(device))
            MockTile(tileSunset, listOf(dropbox, onedrive))
        }
        Spacer(modifier = Modifier.height(20.dp))
        BadgeLegend()
    }
}

@Composable
private fun MockTile(
    colors: List<Color>,
    badges: List<ImageVector>,
    size: Dp = 96.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(4.dp))
            .background(Brush.linearGradient(colors)),
    ) {
        if (badges.isNotEmpty()) {
            BadgePill(
                icons = badges,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp),
            )
        }
    }
}

/** Same look as the grid's SourceBadges pill: dark scrim, small white icons. */
@Composable
private fun BadgePill(icons: List<ImageVector>, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icons.forEach { icon ->
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun BadgeLegend() {
    // Registry order keeps the legend in step with the badge order on real tiles.
    val entries = CONNECTOR_METADATA.values.map { it.icon to it.title } +
        (Icons.Filled.PhotoCamera to "Camera photo")
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.widthIn(max = 320.dp),
    ) {
        entries.chunked(2).forEach { pair ->
            Row(modifier = Modifier.fillMaxWidth()) {
                pair.forEach { (icon, label) ->
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun LongPressArt() {
    val device = getConnectorIcon(LocalConnector.KEY)
    val dropbox = getConnectorIcon(DropboxAuth.KEY)
    val onedrive = getConnectorIcon(OneDriveAuth.KEY)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            MockTile(tileSnow, listOf(device, dropbox), size = 112.dp)
            // Fingertip: a soft disc with a brighter ring, like a press ripple.
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.18f)),
            )
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.35f))
                    .border(2.dp, Color.White.copy(alpha = 0.85f), CircleShape),
            )
        }
        OutlinedCard(modifier = Modifier.widthIn(max = 200.dp)) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(
                    text = "Manage copies",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                MockCopyRow(device, "This device", checked = true)
                MockCopyRow(dropbox, "Dropbox", checked = true)
                MockCopyRow(onedrive, "OneDrive", checked = false, hint = "Add")
            }
        }
    }
}

@Composable
private fun MockCopyRow(icon: ImageVector, label: String, checked: Boolean, hint: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = null)
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = 6.dp, end = 8.dp)
                .size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        if (hint != null) {
            Text(
                text = hint,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun ToolbarArt() {
    val tools = listOf(
        Icons.Filled.Tune to "Filter",
        Icons.Filled.SwapVert to "Sort",
        Icons.Filled.CloudSync to "Backup\nstatus",
        Icons.Filled.Refresh to "Refresh",
        Icons.Filled.Settings to "Settings",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.widthIn(max = 360.dp),
    ) {
        Surface(
            tonalElevation = 3.dp,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                tools.forEach { (icon, label) ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(
                    text = "Backup status",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
                MockRadioRow("Off", selected = false)
                MockRadioRow("Missing from every cloud", selected = true)
                MockRadioRow("Missing from Dropbox", selected = false)
            }
        }
    }
}

@Composable
private fun MockRadioRow(label: String, selected: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = null)
        Spacer(modifier = Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun BulkArt() {
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.widthIn(max = 360.dp),
    ) {
        MockSettingsCard(
            icon = Icons.Filled.ContentCopy,
            title = "Review Duplicates",
            subtitle = "1,204 groups · ~9.6 GB reclaimable",
        )
        MockSettingsCard(
            icon = Icons.Filled.CloudUpload,
            title = "Upload to Dropbox",
            subtitle = "312 photos not backed up there yet",
        )
        MockSettingsCard(
            icon = Icons.Filled.CloudUpload,
            title = "Upload to OneDrive",
            subtitle = "1,058 photos not backed up there yet",
        )
    }
}

@Composable
private fun MockSettingsCard(icon: ImageVector, title: String, subtitle: String) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
