package com.photohub.app.connectors.googlephotos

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
 * Hands out a Google access token valid for at least [EXPIRY_MARGIN_MS] more,
 * transparently refreshing via the stored refresh token. Same pattern as
 * [com.photohub.app.connectors.onedrive.OneDriveTokenProvider]; Google Android
 * clients refresh with just the client id (no secret), so this stays backend-free.
 *
 * Note: while the Cloud project's consent screen is in Testing mode, Google expires
 * refresh tokens after ~7 days — the user re-signs-in from the settings row.
 */
class GooglePhotosTokenProvider(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
    private val clientId: String,
) {

    suspend fun validAccessToken(): String {
        freshToken()?.let { return it }
        return refreshMutex.withLock {
            // Another caller may have refreshed while we waited for the lock.
            freshToken() ?: refresh()
        }
    }

    private fun freshToken(): String? {
        val token = tokenStore.accessToken(GooglePhotosAuth.KEY) ?: return null
        val expiry = tokenStore.expiry(GooglePhotosAuth.KEY)
        return if (expiry > System.currentTimeMillis() + EXPIRY_MARGIN_MS) token else null
    }

    private suspend fun refresh(): String = withContext(Dispatchers.IO) {
        val refreshToken = tokenStore.refreshToken(GooglePhotosAuth.KEY)
        if (refreshToken == null) {
            return@withContext tokenStore.accessToken(GooglePhotosAuth.KEY)
                ?: throw IOException("Google Photos not connected")
        }

        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .build()
        val request = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Google token refresh failed: HTTP ${resp.code}: $text")
            }
            val refreshed = json.decodeFromString(RefreshResponse.serializer(), text)
            tokenStore.saveAccessToken(GooglePhotosAuth.KEY, refreshed.accessToken)
            tokenStore.saveExpiry(
                GooglePhotosAuth.KEY,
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
    @SerialName("expires_in") val expiresInSeconds: Long = 3_600,
)
