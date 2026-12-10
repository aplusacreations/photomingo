package com.photohub.app.connectors

import android.app.Application
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.dropbox.DropboxConnector
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.onedrive.OneDriveConnector
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.pcloud.PCloudConnector
import com.photohub.app.connectors.webdav.WebDavConnector
import com.photohub.app.data.AlbumStore
import com.photohub.app.data.TokenStore

/** Central registry for all photo source connectors. */
interface ConnectorFactory {
    /** Returns map of connector key -> connector instance. */
    fun create(): Map<String, Connector>
}

/**
 * Default implementation: Dropbox + Local (device) + OneDrive when available.
 * Connectors are returned in a consistent order (Local first, then clouds).
 */
class DefaultConnectorFactory(
    private val app: Application,
    private val tokenStore: TokenStore,
    private val albumStore: AlbumStore,
) : ConnectorFactory {
    override fun create(): Map<String, Connector> = linkedMapOf(
        // Local device source (always available; permissions gated at use time).
        LocalConnector.KEY to LocalConnector(app, albumStore),
        // Dropbox (available if connected).
        DropboxAuth.KEY to DropboxConnector(tokenStore),
        // OneDrive (available if connected).
        OneDriveAuth.KEY to OneDriveConnector(tokenStore),
        // pCloud (available if connected).
        PCloudAuth.KEY to PCloudConnector(tokenStore),
        // Generic WebDAV server (available once set up in Settings).
        WebDavConnector.KEY to WebDavConnector(tokenStore),
    )
}
