package com.photohub.app.connectors.dropbox

import com.photohub.app.BuildConfig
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
 * Hands out a Dropbox access token that is valid for at least [EXPIRY_MARGIN_MS] more,
 * transparently refreshing via the stored refresh token when needed. Dropbox access
 * tokens live ~4h; refresh tokens are long-lived and reusable, and a PKCE public client
 * refreshes with just the app key (no secret), so this stays backend-free.
 *
 * The refresh is guarded by a process-wide mutex shared across instances (the gallery
 * connector and the Coil thumbnail fetcher each build their own provider), so a burst of
 * concurrent callers triggers a single network refresh — late arrivals re-check the
 * store under the lock and reuse the fresh token. Sessions created before expiry
 * tracking existed have expiry 0 and self-heal by refreshing on first use.
 */
class DropboxTokenProvider(
    private val tokenStore: TokenStore,
    private val http: OkHttpClient = OkHttpClient(),
    private val clientId: String = BuildConfig.DROPBOX_APP_KEY,
) {

    suspend fun validAccessToken(): String {
        freshToken()?.let { return it }
        return refreshMutex.withLock {
            // Another caller may have refreshed while we waited for the lock.
            freshToken() ?: refresh()
        }
    }

    private fun freshToken(): String? {
        val token = tokenStore.accessToken(DropboxAuth.KEY) ?: return null
        val expiry = tokenStore.expiry(DropboxAuth.KEY)
        return if (expiry > System.currentTimeMillis() + EXPIRY_MARGIN_MS) token else null
    }

    private suspend fun refresh(): String = withContext(Dispatchers.IO) {
        val refreshToken = tokenStore.refreshToken(DropboxAuth.KEY)
        if (refreshToken == null) {
            // Shouldn't happen (auth always requests offline access), but fall back to
            // the stored access token and let the API call surface any 401.
            return@withContext tokenStore.accessToken(DropboxAuth.KEY)
                ?: throw IOException("Dropbox not connected")
        }

        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .build()
        val request = Request.Builder()
            .url("https://api.dropboxapi.com/oauth2/token")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Dropbox token refresh failed: HTTP ${resp.code}: $text")
            }
            val refreshed = json.decodeFromString(RefreshResponse.serializer(), text)
            tokenStore.saveAccessToken(DropboxAuth.KEY, refreshed.accessToken)
            tokenStore.saveExpiry(
                DropboxAuth.KEY,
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
    // Dropbox currently issues 14400s (4h) tokens; default defensively if omitted.
    @SerialName("expires_in") val expiresInSeconds: Long = 14_400,
)
