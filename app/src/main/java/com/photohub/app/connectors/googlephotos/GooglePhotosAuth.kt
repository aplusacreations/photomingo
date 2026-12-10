package com.photohub.app.connectors.googlephotos

import android.net.Uri
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues

/**
 * Google OAuth 2.0 configuration for the Photos PICKER flow (PKCE, Android client —
 * no secret). Google Photos is NOT a connector: the full-library API was withdrawn
 * in March 2025, so the only integration is a one-way import through the Picker API
 * (the user hand-picks photos in Google's own UI; see [GooglePhotosImporter]).
 *
 * Unlike Dropbox/OneDrive, Google Android clients must redirect to the REVERSED
 * client id as a custom scheme; the manifest merges a second intent-filter onto
 * AppAuth's receiver activity for it (see AndroidManifest.xml).
 */
object GooglePhotosAuth {
    const val KEY = "googlephotos"

    /** Only Picker session access — no library-wide scope exists anymore. */
    const val SCOPE_PICKER = "https://www.googleapis.com/auth/photospicker.mediaitems.readonly"

    // openid+email so the id_token carries the account email for the settings row
    // (saves a userinfo network call).
    private val SCOPES = listOf("openid", "email", SCOPE_PICKER)

    val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
        Uri.parse("https://oauth2.googleapis.com/token"),
    )

    /** "123-abc.apps.googleusercontent.com" -> "com.googleusercontent.apps.123-abc:/oauth2redirect". */
    fun redirectUri(clientId: String): Uri {
        val reversed = "com.googleusercontent.apps." + clientId.removeSuffix(".apps.googleusercontent.com")
        return Uri.parse("$reversed:/oauth2redirect")
    }

    fun authRequest(clientId: String): AuthorizationRequest =
        AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            redirectUri(clientId),
        )
            .setScopes(SCOPES)
            .build()
}
