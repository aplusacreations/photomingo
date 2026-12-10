package com.photohub.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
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
 * Full-screen bulk upload overlay (main-window, not a Dialog — same insets gotcha as
 * Settings/Duplicates). Lists every local photo missing from one chosen cloud and
 * uploads whichever ones stay checked. Pre-checks every eligible row so "back up
 * everything" is a single Apply, but each row can be un-checked first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BulkUploadScreen(
    state: BulkUploadState,
    onToggleRow: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var showConfirm by remember { mutableStateOf(false) }

    val selectedCount = state.rows.count { it.selected }

    Surface(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Upload to ${state.targetTitle}") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            bottomBar = {
                if (selectedCount > 0 && !state.running) {
                    Surface(tonalElevation = 3.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Button(onClick = { showConfirm = true }) {
                                Text("Upload $selectedCount (~${formatBytes(state.selectedBytes)})")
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
                        Text("Uploading $done of $total…", style = MaterialTheme.typography.bodyMedium)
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

                if (state.rows.isEmpty() && !state.running) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "Everything is already backed up here.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (!state.running) {
                    Text(
                        text = "${state.rows.size} missing · ~${formatBytes(state.selectedBytes)} selected",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Row(modifier = Modifier.padding(horizontal = 12.dp)) {
                        TextButton(onClick = { onSelectAll(true) }) { Text("All") }
                        TextButton(onClick = { onSelectAll(false) }) { Text("None") }
                    }
                    LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        items(state.rows, key = { it.groupKey }) { row ->
                            BulkUploadRowCard(row = row, onToggle = { onToggleRow(row.groupKey) })
                        }
                    }
                }
            }
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("Upload changes?") },
            text = {
                Text(
                    "$selectedCount photo${if (selectedCount == 1) "" else "s"} will upload to " +
                        "${state.targetTitle} (~${formatBytes(state.selectedBytes)}). This uses network " +
                        "data and may take a while for a large batch.",
                )
            },
            confirmButton = {
                TextButton(onClick = { showConfirm = false; onRun() }) { Text("Upload") }
            },
            dismissButton = { TextButton(onClick = { showConfirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun BulkUploadRowCard(row: BulkUploadRow, onToggle: () -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = row.selected, onCheckedChange = { onToggle() }, enabled = row.eligible)
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(row.photo.item.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = row.hint ?: row.sizeBytes?.let { formatBytes(it) } ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (row.hint != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.width(8.dp))
            AsyncImage(
                model = thumbnailModel(row.photo.item),
                contentDescription = row.photo.item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            )
        }
    }
}
