package com.photohub.app.connectors.onedrive

import android.net.Uri
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues

/**
 * Microsoft OneDrive OAuth 2.0 configuration for the PKCE (public client) flow.
 *
 * OneDrive exposes a simpler auth model than Dropbox: photos are under /drive/root/children
 * and support standard files/metadata APIs. Like Dropbox, AppAuth handles PKCE automatically.
 *
 * The client ID must be registered in the Azure AD portal with the redirect URI's scheme
 * (`com.photomingo.app`) matching one registered there.
 *
 * TODO: Read ONEDRIVE_CLIENT_ID from local.properties in build.gradle.kts, similar to Dropbox.
 */
object OneDriveAuth {
    const val KEY = "onedrive"

    const val REDIRECT_URI = "com.photomingo.app://oauth2redirect"

    // /consumers, not /common: the app registration is "Personal Microsoft accounts
    // only" (signInAudience=PersonalMicrosoftAccount), and AAD rejects such clients on
    // /common right after username entry — the browser bounces back with an error
    // before the password page ever shows.
    private const val AUTH_ENDPOINT = "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize"
    private const val TOKEN_ENDPOINT = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"

    // Scopes: Files.ReadWrite covers listing/reading AND the manage-copies write ops
    // (upload/delete); offline_access for refresh tokens. Sessions granted under the
    // old Files.Read scope keep listing but 403 on writes until the user re-connects.
    private val SCOPES = listOf(
        "Files.ReadWrite",
        "offline_access",
    )

    val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse(AUTH_ENDPOINT),
        Uri.parse(TOKEN_ENDPOINT),
    )

    fun authRequest(clientId: String): AuthorizationRequest =
        AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            Uri.parse(REDIRECT_URI),
        )
            .setScopes(SCOPES)
            .build()
}
