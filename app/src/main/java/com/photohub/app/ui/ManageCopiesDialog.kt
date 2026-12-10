package com.photohub.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.photohub.app.connectors.local.LocalConnector

/**
 * Long-press source manager: one row per connected source, checkbox marks where a
 * copy exists. Checking copies the photo to that source; unchecking removes it (after
 * the confirmation dialog below — removal is gated on hash-verified identity and, for
 * the device, on the Settings switch; see GalleryViewModel.copyRow).
 */
@Composable
fun ManageCopiesDialog(
    state: ManageCopiesState,
    onToggle: (String) -> Unit,
    onConfirmRemove: () -> Unit,
    onCancelRemove: () -> Unit,
    onReconnectDropbox: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Copies") },
        text = {
            Column {
                Text(
                    text = state.photoName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                state.rows.forEach { row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (row.busy) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(12.dp)
                                    .size(24.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Checkbox(
                                checked = row.present,
                                onCheckedChange = { onToggle(row.key) },
                                enabled = row.enabled,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(row.title, style = MaterialTheme.typography.bodyLarge)
                            when {
                                row.error != null -> Text(
                                    text = row.error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )

                                row.hint != null -> Text(
                                    text = row.hint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (state.needsDropboxReauth) {
                    TextButton(onClick = onReconnectDropbox) {
                        Text("Re-connect Dropbox to allow this")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )

    val removeKey = state.confirmRemoveKey
    if (removeKey != null) {
        val message = if (removeKey == LocalConnector.KEY) {
            "Move \"${state.photoName}\" to the device trash? You can restore it from " +
                "your gallery's trash for about 30 days."
        } else {
            "Delete \"${state.photoName}\"? Most cloud services keep deleted files " +
                "recoverable for 30 days."
        }
        AlertDialog(
            onDismissRequest = onCancelRemove,
            title = { Text("Remove copy?") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = onConfirmRemove) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = onCancelRemove) { Text("Cancel") } },
        )
    }
}
