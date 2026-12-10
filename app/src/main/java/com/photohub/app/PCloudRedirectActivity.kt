package com.photohub.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.data.TokenStore

/**
 * Catches the pCloud token-flow redirect (`com.photomingo.app.pcloud://oauth2redirect#…`),
 * stores the token + API host, and hands control back to [MainActivity] with
 * CLEAR_TOP — which also pops the Custom Tab the consent page was shown in.
 *
 * AppAuth cannot be used here: pCloud has no PKCE, and its token flow returns the
 * access token in the URI fragment, which AppAuth's code-flow parser ignores.
 */
class PCloudRedirectActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        val result = uri?.let(PCloudAuth::parseRedirect)
        val forward = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        if (result != null && result.state == pendingState(this)) {
            val store = TokenStore(this)
            store.saveAccessToken(PCloudAuth.KEY, result.accessToken)
            store.saveServerUrl(PCloudAuth.KEY, result.apiHost)
            // Not a real expiry — pCloud OAuth tokens never expire; nothing refreshes it.
            store.saveExpiry(PCloudAuth.KEY, Long.MAX_VALUE)
            forward.putExtra(EXTRA_CONNECTED, true)
        } else {
            val why = when {
                result == null -> uri?.let(PCloudAuth::redirectError) ?: "pCloud authorization cancelled"
                else -> "pCloud authorization failed: state mismatch"
            }
            forward.putExtra(EXTRA_ERROR, why)
        }
        clearPendingState(this)
        startActivity(forward)
        finish()
    }

    companion object {
        const val EXTRA_CONNECTED = "pcloud_connected"
        const val EXTRA_ERROR = "pcloud_error"

        private const val PREFS = "pcloud_auth"
        private const val KEY_STATE = "state"

        /** Remember the `state` nonce sent with the authorize request. */
        fun savePendingState(context: android.content.Context, state: String) =
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_STATE, state).apply()

        private fun pendingState(context: android.content.Context): String? =
            context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_STATE, null)

        private fun clearPendingState(context: android.content.Context) =
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_STATE).apply()
    }
}
