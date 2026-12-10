package com.photohub.app.connectors

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudCircle
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Storage
import androidx.compose.ui.graphics.vector.ImageVector
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.googlephotos.GooglePhotosAuth
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.webdav.WebDavConnector

/** Display metadata for a connector (title, icon, login button label). */
data class ConnectorMetadata(
    val title: String,
    val icon: ImageVector,
    val loginLabel: String = "Log in",
)

/** Global metadata for all known connectors (used by UI to render dynamically). */
val CONNECTOR_METADATA = mapOf(
    LocalConnector.KEY to ConnectorMetadata(
        title = "This device",
        icon = Icons.Filled.Smartphone,
        loginLabel = "Allow access",
    ),
    DropboxAuth.KEY to ConnectorMetadata(
        title = "Dropbox",
        icon = Icons.Filled.Cloud,
        loginLabel = "Log in",
    ),
    // Outlined cloud, so OneDrive is distinguishable from Dropbox's filled cloud on tiles.
    OneDriveAuth.KEY to ConnectorMetadata(
        title = "OneDrive",
        icon = Icons.Filled.CloudQueue,
        loginLabel = "Log in",
    ),
    // Cloud-in-a-circle: distinct from Dropbox's filled and OneDrive's outlined clouds.
    PCloudAuth.KEY to ConnectorMetadata(
        title = "pCloud",
        icon = Icons.Filled.CloudCircle,
        loginLabel = "Log in",
    ),
    // Server-drawer icon: a WebDAV source is a NAS/self-hosted box, not a branded cloud.
    WebDavConnector.KEY to ConnectorMetadata(
        title = "WebDAV",
        icon = Icons.Filled.Storage,
        loginLabel = "Set up",
    ),
    // NOT a connector (Picker-only import flow) — display metadata for its settings
    // row and provenance badge. connectorRows() iterates the connectors map, so this
    // entry never renders as a photo source.
    GooglePhotosAuth.KEY to ConnectorMetadata(
        title = "Google Photos",
        icon = Icons.Filled.PhotoLibrary,
        loginLabel = "Import",
    ),
)

/** Get a connector's display title, or its key if metadata is missing. */
fun getConnectorTitle(key: String): String =
    CONNECTOR_METADATA[key]?.title ?: key

/** Get a connector's login button label (e.g., "Log in" vs "Allow access"). */
fun getConnectorLoginLabel(key: String): String =
    CONNECTOR_METADATA[key]?.loginLabel ?: "Connect"

/** Get a connector's icon, or a default cloud icon if metadata is missing. */
fun getConnectorIcon(key: String): ImageVector =
    CONNECTOR_METADATA[key]?.icon ?: Icons.Filled.Cloud
