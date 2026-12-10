package com.photohub.app.connectors.pcloud

import android.net.Uri

/**
 * pCloud OAuth 2.0 configuration — the **token (implicit) flow**, not PKCE.
 *
 * pCloud's `oauth2_token` code exchange requires the client secret, which a shipped
 * Android app cannot hold, and pCloud offers no PKCE variant. The token flow instead
 * returns the access token straight to the redirect URI, in the fragment:
 * `<redirect>#access_token=…&locationid=…&hostname=…` (see [REDIRECT_URI] for how
 * that reaches [com.photohub.app.PCloudRedirectActivity]).
 *
 * pCloud OAuth tokens do not expire; there is no refresh token. `hostname` selects
 * the data-center API host (US `api.pcloud.com` / EU `eapi.pcloud.com`) — every later
 * call must go to that host, so it is persisted next to the token.
 */
object PCloudAuth {
    const val KEY = "pcloud"

    const val REDIRECT_SCHEME = "com.photomingo.app.pcloud"

    /**
     * pCloud's console only accepts https redirect URIs, so the token lands on a page
     * of ours. Android App Links (assetlinks.json on photomingo.app) route that URL
     * straight into PCloudRedirectActivity; if the link is not verified the page
     * bounces to `com.photomingo.app.pcloud://oauth2redirect` via an "Open Photomingo"
     * button. Either way the fragment (with the token) rides along.
     */
    const val REDIRECT_URI = "https://photomingo.app/auth/pcloud"

    const val DEFAULT_API_HOST = "api.pcloud.com"

    private const val AUTHORIZE_ENDPOINT = "https://my.pcloud.com/oauth2/authorize"

    /** Browser URL that starts the consent flow; [state] is echoed back for CSRF checking. */
    fun authorizeUrl(clientId: String, state: String): Uri =
        Uri.parse(AUTHORIZE_ENDPOINT).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "token")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("state", state)
            .build()

    /** Parsed token-flow redirect. */
    data class Result(
        val accessToken: String,
        val apiHost: String,
        val state: String?,
    )

    /**
     * Parse the redirect the browser handed us. The token flow puts parameters in the
     * fragment; the query is checked too in case pCloud ever moves them.
     * Returns null when no token is present (user cancelled, or an error redirect).
     */
    fun parseRedirect(uri: Uri): Result? {
        val params = LinkedHashMap<String, String>()
        fun absorb(raw: String?) {
            raw?.split('&')?.forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    params[Uri.decode(pair.substring(0, idx))] = Uri.decode(pair.substring(idx + 1))
                }
            }
        }
        absorb(uri.encodedQuery)
        absorb(uri.encodedFragment)
        val token = params["access_token"]?.takeIf { it.isNotBlank() } ?: return null
        return Result(
            accessToken = token,
            apiHost = params["hostname"]?.takeIf { it.isNotBlank() } ?: DEFAULT_API_HOST,
            state = params["state"],
        )
    }

    /** Error text from a failed redirect, if pCloud supplied one. */
    fun redirectError(uri: Uri): String? =
        uri.getQueryParameter("error_description")
            ?: uri.getQueryParameter("error")
            ?: uri.encodedFragment
                ?.split('&')
                ?.firstOrNull { it.startsWith("error=") }
                ?.substringAfter('=')
                ?.let(Uri::decode)
}
