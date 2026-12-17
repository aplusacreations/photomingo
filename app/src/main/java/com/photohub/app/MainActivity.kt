package com.photohub.app

import android.content.Intent
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.googlephotos.GooglePhotosAuth
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.data.TokenStore
import com.photohub.app.ui.GalleryScreen
import com.photohub.app.ui.GalleryViewModel
import com.photohub.app.ui.theme.PhotoHubTheme
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.NoClientAuthentication

/**
 * Single-activity host. Owns the AppAuth [AuthorizationService] (it needs an Activity
 * context and must be disposed), launches the Dropbox authorization intent, and hands
 * the resulting tokens to [TokenStore] before telling the [GalleryViewModel] to load.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: GalleryViewModel by viewModels()
    private lateinit var authService: AuthorizationService
    private lateinit var tokenStore: TokenStore
    private var currentAuthSource: String? = null  // Track which source is being authenticated

    private val authLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (data == null) {
            viewModel.onAuthError("Authorization cancelled")
            return@registerForActivityResult
        }
        val response = AuthorizationResponse.fromIntent(data)
        val error = AuthorizationException.fromIntent(data)
        if (response != null) {
            exchangeCodeForToken(response)
        } else {
            viewModel.onAuthError(error?.errorDescription ?: "Authorization failed")
        }
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        viewModel.onLocalPermissionResult(results.values.any { it })
    }

    // Result deliberately ignored: IndexWorker runs either way, its progress
    // notification just stays hidden when the user declines.
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        authService = AuthorizationService(this)
        tokenStore = TokenStore(this)

        // On the very first launch the guided tour is up; let it finish before the
        // system permission prompts stack on top of it. Every later launch resolves
        // immediately (the tour flow is already false) and asks up front as before.
        lifecycleScope.launch {
            viewModel.tutorial.first { !it }
            requestStartupPermissions()
        }

        handlePCloudRedirectResult(intent)

        setContent {
            PhotoHubTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    GalleryScreen(
                        viewModel = viewModel,
                        onConnectDropbox = ::startDropboxAuth,
                        onGrantLocal = ::requestMediaPermission,
                        onConnectOneDrive = ::startOneDriveAuth,
                        onConnectGooglePhotos = ::startGooglePhotosAuth,
                        onConnectPCloud = ::startPCloudAuth,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePCloudRedirectResult(intent)
    }

    /**
     * PCloudRedirectActivity relaunches us (CLEAR_TOP, popping the consent tab) with
     * the outcome as extras - it already stored the token, so just tell the ViewModel.
     */
    private fun handlePCloudRedirectResult(intent: Intent?) {
        if (intent == null) return
        when {
            intent.getBooleanExtra(PCloudRedirectActivity.EXTRA_CONNECTED, false) -> {
                intent.removeExtra(PCloudRedirectActivity.EXTRA_CONNECTED)
                viewModel.onPCloudConnected()
            }
            intent.hasExtra(PCloudRedirectActivity.EXTRA_ERROR) -> {
                val message = intent.getStringExtra(PCloudRedirectActivity.EXTRA_ERROR).orEmpty()
                intent.removeExtra(PCloudRedirectActivity.EXTRA_ERROR)
                viewModel.onAuthError(message)
            }
        }
    }

    /**
     * Camera-roll access — including ACCESS_MEDIA_LOCATION, so installs that predate
     * it get re-prompted (without it, MediaStore redacts GPS EXIF and content hashes
     * don't match true bytes) — plus, on Android 13+, the notification grant that
     * makes the indexing foreground-service notification visible.
     */
    private fun requestStartupPermissions() {
        if (!hasMediaPermission()) {
            mediaPermissionLauncher.launch(LocalConnector.requestPermissions())
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun hasMediaPermission(): Boolean =
        LocalConnector.requestPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestMediaPermission() {
        mediaPermissionLauncher.launch(LocalConnector.requestPermissions())
    }

    private fun startDropboxAuth() {
        val clientId = BuildConfig.DROPBOX_APP_KEY
        if (clientId.isBlank()) {
            viewModel.onAuthError(
                "Missing DROPBOX_APP_KEY. Add it to local.properties (see local.properties.sample).",
            )
            return
        }
        currentAuthSource = DropboxAuth.KEY
        val request = DropboxAuth.authRequest(clientId)
        authLauncher.launch(authService.getAuthorizationRequestIntent(request))
    }

    private fun startOneDriveAuth() {
        val clientId = BuildConfig.ONEDRIVE_CLIENT_ID
        if (clientId.isBlank()) {
            viewModel.onAuthError(
                "Missing ONEDRIVE_CLIENT_ID. Add it to local.properties (see local.properties.sample).",
            )
            return
        }
        currentAuthSource = OneDriveAuth.KEY
        val request = OneDriveAuth.authRequest(clientId)
        authLauncher.launch(authService.getAuthorizationRequestIntent(request))
    }

    /**
     * pCloud: token (implicit) flow in a Custom Tab - no AppAuth (no PKCE on pCloud's
     * side). The redirect lands in PCloudRedirectActivity, which stores the token and
     * comes back through [onNewIntent].
     */
    private fun startPCloudAuth() {
        val clientId = BuildConfig.PCLOUD_CLIENT_ID
        if (clientId.isBlank()) {
            viewModel.onAuthError(
                "Missing PCLOUD_CLIENT_ID. Add it to local.properties (see local.properties.sample).",
            )
            return
        }
        val state = java.util.UUID.randomUUID().toString()
        PCloudRedirectActivity.savePendingState(this, state)
        try {
            CustomTabsIntent.Builder().build().launchUrl(this, PCloudAuth.authorizeUrl(clientId, state))
        } catch (e: android.content.ActivityNotFoundException) {
            viewModel.onAuthError("A web browser is required to log in to pCloud.")
        }
    }

    private fun startGooglePhotosAuth() {
        val clientId = BuildConfig.GOOGLE_CLIENT_ID
        if (clientId.isBlank()) {
            viewModel.onAuthError(
                "Missing GOOGLE_CLIENT_ID. Add it to local.properties (see local.properties.sample).",
            )
            return
        }
        currentAuthSource = GooglePhotosAuth.KEY
        val request = GooglePhotosAuth.authRequest(clientId)
        authLauncher.launch(authService.getAuthorizationRequestIntent(request))
    }

    override fun onResume() {
        super.onResume()
        // Returning from the Google Photos picker (a browser tab) — check the session
        // immediately instead of waiting out the current poll interval.
        viewModel.onAppResumed()
    }

    private fun exchangeCodeForToken(response: AuthorizationResponse) {
        val source = currentAuthSource ?: run {
            viewModel.onAuthError("Auth source not specified")
            return
        }

        authService.performTokenRequest(
            response.createTokenExchangeRequest(),
            NoClientAuthentication.INSTANCE,
        ) { tokenResponse, ex ->
            if (tokenResponse != null) {
                tokenStore.saveAccessToken(source, tokenResponse.accessToken)
                tokenStore.saveRefreshToken(source, tokenResponse.refreshToken)
                // Epoch millis; 0 (unknown) makes TokenProviders refresh on first use.
                tokenStore.saveExpiry(source, tokenResponse.accessTokenExpirationTime ?: 0L)
                when (source) {
                    DropboxAuth.KEY -> viewModel.onDropboxConnected(
                        // Dropbox returns the account_id alongside the tokens.
                        tokenResponse.additionalParameters["account_id"],
                    )
                    OneDriveAuth.KEY -> viewModel.onOneDriveConnected()
                    GooglePhotosAuth.KEY -> viewModel.onGooglePhotosConnected(tokenResponse.idToken)
                    else -> viewModel.onAuthError("Unknown auth source: $source")
                }
            } else {
                viewModel.onAuthError(ex?.errorDescription ?: "Token exchange failed")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::authService.isInitialized) authService.dispose()
    }
}
