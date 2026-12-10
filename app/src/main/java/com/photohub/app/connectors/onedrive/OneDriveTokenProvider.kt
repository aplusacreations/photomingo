package com.photohub.app.connectors.onedrive

import com.photohub.app.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Hands out a OneDrive access token that is valid for at least [EXPIRY_MARGIN_MS] more,
 * transparently refreshing via the stored refresh token when needed. Follows the same
 * pattern as [DropboxTokenProvider] but for Microsoft's OAuth endpoints.
 *
 * OneDrive access tokens are typically 1h; refresh tokens are long-lived. A PKCE public
 * client refreshes with just the app ID (no secret), so this stays backend-free.
 */
class OneDriveTokenProvider(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
    private val clientId: String,  // Must be provided at construction (from AppAuth result)
) {

    suspend fun validAccessToken(): String {
        freshToken()?.let { return it }
        return refreshMutex.withLock {
            // Another caller may have refreshed while we waited for the lock.
            freshToken() ?: refresh()
        }
    }

    private fun freshToken(): String? {
        val token = tokenStore.accessToken(OneDriveAuth.KEY) ?: return null
        val expiry = tokenStore.expiry(OneDriveAuth.KEY)
        return if (expiry > System.currentTimeMillis() + EXPIRY_MARGIN_MS) token else null
    }

    private suspend fun refresh(): String = withContext(Dispatchers.IO) {
        val refreshToken = tokenStore.refreshToken(OneDriveAuth.KEY)
        if (refreshToken == null) {
            // Shouldn't happen (auth always requests offline_access), but fall back to
            // the stored access token and let the API call surface any 401.
            return@withContext tokenStore.accessToken(OneDriveAuth.KEY)
                ?: throw IOException("OneDrive not connected")
        }

        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .build()
        val request = Request.Builder()
            .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/token")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("OneDrive token refresh failed: HTTP ${resp.code}: $text")
            }
            val refreshed = json.decodeFromString(RefreshResponse.serializer(), text)
            tokenStore.saveAccessToken(OneDriveAuth.KEY, refreshed.accessToken)
            tokenStore.saveExpiry(
                OneDriveAuth.KEY,
                System.currentTimeMillis() + refreshed.expiresInSeconds * 1000,
            )
            refreshed.accessToken
        }
    }

    private companion object {
        /** Refresh a bit early so an in-flight request never carries a just-expired token. */
        const val EXPIRY_MARGIN_MS = 60_000L
        val refreshMutex = Mutex()
        val json = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
private data class RefreshResponse(
    @SerialName("access_token") val accessToken: String,
    // OneDrive currently issues 3600s (1h) tokens; default defensively if omitted.
    @SerialName("expires_in") val expiresInSeconds: Long = 3_600,
)
