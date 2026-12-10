package com.photohub.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.photohub.app.connectors.googlephotos.GooglePhotosAuth

/**
 * Full-screen settings overlay (main-window, not a Dialog — see the viewer-insets
 * gotcha). Lists every connector with its connection status: a connected account
 * shows its name and a logout button, a disconnected one shows a login button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: SettingsState,
    onLogin: (String) -> Unit,
    onLogout: (String) -> Unit,
    onToggleBadge: (String) -> Unit,
    onToggleDeviceRemoval: () -> Unit,
    onGooglePhotosImport: () -> Unit = {},
    onGooglePhotosCancel: () -> Unit = {},
    onReviewDuplicates: () -> Unit = {},
    onBulkUpload: (String) -> Unit = {},
    onShowTutorial: () -> Unit = {},
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Surface(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Settings") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Photo sources",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.rows.forEach { row ->
                    ConnectorCard(
                        row = row,
                        working = state.working,
                        onLogin = onLogin,
                        onLogout = onLogout,
                    )
                }
                GooglePhotosCard(
                    state = state.googlePhotos,
                    onImport = onGooglePhotosImport,
                    onCancel = onGooglePhotosCancel,
                    onLogout = onLogout,
                )

                Text(
                    text = "Thumbnail badges",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        state.badges.forEach { badge ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = badge.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = badge.enabled,
                                    onCheckedChange = { onToggleBadge(badge.key) },
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Device photos",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Allow removing photos from this device",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = "Removed photos go to your gallery's trash for about 30 days.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.allowDeviceRemoval,
                            onCheckedChange = { onToggleDeviceRemoval() },
                        )
                    }
                }

                if (state.backupTargets.isNotEmpty()) {
                    Text(
                        text = "Backup",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    state.backupTargets.forEach { target ->
                        OutlinedCard(
                            onClick = { onBulkUpload(target.key) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Upload to ${target.title}", style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = "${target.missingCount} photos not backed up there yet",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "Cleanup",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedCard(
                    onClick = onReviewDuplicates,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Review Duplicates", style = MaterialTheme.typography.bodyLarge)
                            val summary = state.duplicatesSummary
                            Text(
                                text = if (summary.groupCount > 0) {
                                    "${summary.groupCount} groups · ~${formatBytes(summary.reclaimableBytes)} reclaimable"
                                } else {
                                    "No duplicates found"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Text(
                    text = "Help",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedCard(
                    onClick = onShowTutorial,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("How to use Photomingo", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Replay the quick tour: badges, copies, backup status, Google Photos.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Text(
                    text = "Support",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                val uriHandler = LocalUriHandler.current
                OutlinedCard(
                    onClick = { uriHandler.openUri("https://ko-fi.com/photomingoapp") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Buy me a coffee ☕", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Enjoying Photomingo? A tip helps keep it going.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Google Photos row: not a photo source (the Picker API is import-only), so it gets
 * its own card. Import is always the CTA — when disconnected it signs in first and
 * the import continues from there.
 */
@Composable
private fun GooglePhotosCard(
    state: GooglePhotosState,
    onImport: () -> Unit,
    onCancel: () -> Unit,
    onLogout: (String) -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Google Photos", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = state.statusText
                        ?: state.accountName?.takeIf { state.connected }
                        ?: if (state.connected) "Connected" else "Not connected",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.connected || state.statusText != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (state.importing) {
                OutlinedButton(onClick = onCancel) { Text("Cancel") }
            } else {
                if (state.connected) {
                    OutlinedButton(
                        onClick = { onLogout(GooglePhotosAuth.KEY) },
                        modifier = Modifier.padding(end = 8.dp),
                    ) {
                        Text("Log out")
                    }
                }
                Button(onClick = onImport) { Text("Import") }
            }
        }
    }
}

@Composable
private fun ConnectorCard(
    row: ConnectorRow,
    working: Boolean,
    onLogin: (String) -> Unit,
    onLogout: (String) -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(row.title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = when {
                        row.connected -> row.accountName ?: "Connected"
                        else -> "Not connected"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (row.connected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            when {
                !row.connected ->
                    Button(onClick = { onLogin(row.key) }, enabled = !working) {
                        Text(row.loginLabel)
                    }

                row.canLogout ->
                    OutlinedButton(onClick = { onLogout(row.key) }, enabled = !working) {
                        Text("Log out")
                    }
            }
        }
    }
}
