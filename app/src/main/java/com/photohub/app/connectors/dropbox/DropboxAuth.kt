package com.photohub.app.connectors.dropbox

import android.net.Uri
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues

/**
 * Dropbox OAuth 2.0 configuration for the PKCE (public client) flow.
 *
 * AppAuth adds the PKCE code_challenge/code_verifier automatically, so no client
 * secret is needed — which is exactly why v1 can stay backend-free. `token_access_type
 * = offline` asks Dropbox for a refresh token (access tokens are short-lived).
 *
 * The redirect URI's scheme (`com.photomingo.app`) is wired through the
 * `appAuthRedirectScheme` manifest placeholder and must be registered verbatim in the
 * Dropbox App Console under the app's OAuth 2 redirect URIs.
 */
object DropboxAuth {
    const val KEY = "dropbox"

    const val REDIRECT_URI = "com.photomingo.app://oauth2redirect"

    private const val AUTH_ENDPOINT = "https://www.dropbox.com/oauth2/authorize"
    private const val TOKEN_ENDPOINT = "https://api.dropboxapi.com/oauth2/token"

    private val SCOPES = listOf(
        "account_info.read",
        "files.metadata.read",
        "files.content.read",
        // Write scope for the source manager (upload/delete). Sessions granted before
        // this was added hit 409 missing_scope on writes -> the UI prompts a re-connect.
        "files.content.write",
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
            .setAdditionalParameters(mapOf("token_access_type" to "offline"))
            .build()
}
