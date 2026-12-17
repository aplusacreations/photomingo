package com.photohub.app.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Per-source OAuth token storage backed by EncryptedSharedPreferences (keys held in
 * the Android Keystore). Backend-free v1 keeps tokens only on-device.
 *
 * Note: EncryptedSharedPreferences is deprecated in recent Jetpack Security but is
 * still functional; revisit the storage layer when we add a backend.
 */
class TokenStore(context: Context) {

    private val prefs by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun saveAccessToken(source: String, token: String?) =
        prefs.edit().putString(accessKey(source), token).apply()

    fun accessToken(source: String): String? = prefs.getString(accessKey(source), null)

    fun saveRefreshToken(source: String, token: String?) =
        prefs.edit().putString(refreshKey(source), token).apply()

    fun refreshToken(source: String): String? = prefs.getString(refreshKey(source), null)

    fun saveExpiry(source: String, epochMillis: Long) =
        prefs.edit().putLong(expiryKey(source), epochMillis).apply()

    /** Access-token expiry as epoch millis; 0 when unknown (treat as already expired). */
    fun expiry(source: String): Long = prefs.getLong(expiryKey(source), 0L)

    fun saveAccountName(source: String, name: String?) =
        prefs.edit().putString(accountKey(source), name).apply()

    fun accountName(source: String): String? = prefs.getString(accountKey(source), null)

    /** Provider's stable account identifier; never use an email for this (not unique). */
    fun saveAccountId(source: String, id: String?) =
        prefs.edit().putString(accountIdKey(source), id).apply()

    fun accountId(source: String): String? = prefs.getString(accountIdKey(source), null)

    /** Provider delta/cursor link marking the last completed sync (null = no baseline). */
    fun saveDeltaToken(source: String, link: String?) =
        prefs.edit().putString(deltaKey(source), link).apply()

    fun deltaToken(source: String): String? = prefs.getString(deltaKey(source), null)

    /** Base URL for self-hosted sources (WebDAV); null for OAuth clouds. */
    fun saveServerUrl(source: String, url: String?) =
        prefs.edit().putString(serverKey(source), url).apply()

    fun serverUrl(source: String): String? = prefs.getString(serverKey(source), null)

    /** Login username for basic-auth sources (the password sits in the access-token slot). */
    fun saveUsername(source: String, name: String?) =
        prefs.edit().putString(usernameKey(source), name).apply()

    fun username(source: String): String? = prefs.getString(usernameKey(source), null)

    fun clear(source: String) =
        prefs.edit()
            .remove(accessKey(source))
            .remove(refreshKey(source))
            .remove(expiryKey(source))
            .remove(accountKey(source))
            .remove(accountIdKey(source))
            .remove(deltaKey(source))
            .remove(serverKey(source))
            .remove(usernameKey(source))
            .apply()

    private fun accessKey(source: String) = "${source}_access"
    private fun refreshKey(source: String) = "${source}_refresh"
    private fun expiryKey(source: String) = "${source}_expiry"
    private fun accountKey(source: String) = "${source}_account"
    private fun accountIdKey(source: String) = "${source}_account_id"
    private fun deltaKey(source: String) = "${source}_delta"
    private fun serverKey(source: String) = "${source}_server"
    private fun usernameKey(source: String) = "${source}_username"

    private companion object {
        const val PREFS_NAME = "photohub_tokens"
    }
}
