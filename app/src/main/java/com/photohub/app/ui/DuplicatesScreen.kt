package com.photohub.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

/**
 * Full-screen bulk duplicate cleanup overlay (main-window, not a Dialog — see the
 * viewer-insets gotcha). Every row edits a pending plan only; nothing runs on-device
 * until "Apply" is confirmed, mirroring the checked-target semantics but batched
 * across every duplicate group at once instead of one photo at a time.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DuplicatesScreen(
    state: DuplicatesState,
    onToggleRow: (groupKey: String, sourceKey: String) -> Unit,
    onApplyPreset: (DuplicatePreset) -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var showConfirm by remember { mutableStateOf(false) }
    var keepSelection by remember { mutableStateOf(emptySet<String>()) }

    val presetSources = state.groups.firstOrNull()?.rows.orEmpty().map { it.sourceKey to it.title }
    val pendingAdds = state.groups.sumOf { g -> g.rows.count { it.target && !it.present } }
    val pendingRemoves = state.groups.sumOf { g -> g.rows.count { !it.target && it.present } }
    val hasPendingChanges = pendingAdds > 0 || pendingRemoves > 0

    Surface(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Duplicates") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            bottomBar = {
                if (hasPendingChanges && !state.running) {
                    Surface(tonalElevation = 3.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Button(onClick = { showConfirm = true }) {
                                Text(applyLabel(pendingRemoves, state.totalReclaimableBytes))
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                if (state.running) {
                    val (done, total) = state.progress ?: (0 to 0)
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Processing $done of $total…", style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(8.dp))
                        LinearProgressIndicator(
                            progress = { if (total > 0) done / total.toFloat() else 0f },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            OutlinedButton(onClick = onCancel) { Text("Cancel") }
                        }
                    }
                }

                if (state.resultSummary != null && !state.running) {
                    OutlinedCard(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(state.resultSummary, style = MaterialTheme.typography.bodyLarge)
                            if (state.failures.isNotEmpty()) {
                                Text(
                                    text = "${state.failures.size} failed:",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                                state.failures.forEach { (name, error) ->
                                    Text(
                                        text = "$name — $error",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }

                if (state.groups.isEmpty() && !state.running) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "No duplicates found.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (!state.running) {
                    Text(
                        text = "${state.groups.size} duplicate groups · ~${formatBytes(state.totalReclaimableBytes)} reclaimable",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Text(
                        text = "Keep on:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Multi-select: e.g. check Dropbox + OneDrive, "Keep selected" then
                        // drops local (or any other unchecked source) wherever it's safe to.
                        presetSources.forEach { (key, title) ->
                            FilterChip(
                                selected = key in keepSelection,
                                onClick = {
                                    keepSelection = if (key in keepSelection) {
                                        keepSelection - key
                                    } else {
                                        keepSelection + key
                                    }
                                },
                                label = { Text(title) },
                            )
                        }
                        Button(
                            onClick = { onApplyPreset(DuplicatePreset.KeepOnly(keepSelection)) },
                            enabled = keepSelection.isNotEmpty(),
                        ) {
                            Text("Keep selected")
                        }
                        TextButton(onClick = {
                            keepSelection = emptySet()
                            onApplyPreset(DuplicatePreset.Reset)
                        }) {
                            Text("Reset")
                        }
                    }
                    LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        items(state.groups, key = { it.groupKey }) { group ->
                            DuplicateGroupCard(group = group, onToggleRow = onToggleRow)
                        }
                    }
                }
            }
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("Apply changes?") },
            text = { Text(confirmMessage(pendingAdds, pendingRemoves, state.totalReclaimableBytes)) },
            confirmButton = {
                TextButton(onClick = { showConfirm = false; onRun() }) {
                    Text("Apply", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { showConfirm = false }) { Text("Cancel") } },
        )
    }
}

private fun applyLabel(removes: Int, reclaimableBytes: Long): String = buildString {
    append("Apply")
    if (removes > 0) append(" (~${formatBytes(reclaimableBytes)})")
}

private fun confirmMessage(adds: Int, removes: Int, reclaimableBytes: Long): String = buildString {
    if (adds > 0) append("$adds cop${if (adds == 1) "y" else "ies"} will be added. ")
    if (removes > 0) {
        append("$removes cop${if (removes == 1) "y" else "ies"} will be removed (~${formatBytes(reclaimableBytes)} freed). ")
        append("Most cloud services and your device's trash keep removed files recoverable for about 30 days.")
    }
}

@Composable
private fun DuplicateGroupCard(
    group: DuplicateGroupUi,
    onToggleRow: (groupKey: String, sourceKey: String) -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(modifier = Modifier.padding(12.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.photo.item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                group.rows.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = row.target,
                            onCheckedChange = { onToggleRow(group.groupKey, row.sourceKey) },
                            enabled = row.eligible,
                        )
                        Spacer(Modifier.width(4.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(row.title, style = MaterialTheme.typography.bodyMedium)
                            row.hint?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (row.present && !row.target) {
                            Text(
                                text = "Remove",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else if (!row.present && row.target) {
                            Text(
                                text = "Add",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            AsyncImage(
                model = thumbnailModel(group.photo.item),
                contentDescription = group.photo.item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            )
        }
    }
}
