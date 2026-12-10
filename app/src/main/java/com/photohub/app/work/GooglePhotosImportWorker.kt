package com.photohub.app.work

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.photohub.app.BuildConfig
import com.photohub.app.MainActivity
import com.photohub.app.R
import com.photohub.app.connectors.DefaultConnectorFactory
import com.photohub.app.connectors.googlephotos.GooglePhotosImportRunner
import com.photohub.app.connectors.googlephotos.GooglePhotosImporter
import com.photohub.app.connectors.googlephotos.GooglePhotosTokenProvider
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.data.AlbumStore
import com.photohub.app.data.PhotoDatabase
import com.photohub.app.data.PhotoRepository
import com.photohub.app.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs a Google Photos import (poll the picker session, then download/dedup/insert)
 * as a foreground-service WorkManager job — same rationale as IndexWorker: the
 * viewModelScope version died the moment the user switched to the browser to pick
 * (Data Saver cuts background network) or left mid-download.
 *
 * The interactive part stays in the ViewModel: it creates the session, opens the
 * picker URL, then enqueues this worker with the session parameters. The ViewModel
 * observes this worker's progress/output to drive the Settings row status text.
 */
class GooglePhotosImportWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runCatching { setForeground(foregroundInfo()) }
        val sessionId = inputData.getString(KEY_SESSION_ID)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "No session"))
        val pollIntervalMs = inputData.getLong(KEY_POLL_INTERVAL_MS, 5_000L)
        val timeoutMs = inputData.getLong(KEY_TIMEOUT_MS, 30 * 60_000L)

        val app = applicationContext as Application
        val tokenStore = TokenStore(app)
        val albumStore = AlbumStore(app)
        val connectors = DefaultConnectorFactory(app, tokenStore, albumStore).create()
        val localConnector = connectors[LocalConnector.KEY] as? LocalConnector
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Local connector unavailable"))
        val importer = GooglePhotosImporter(
            GooglePhotosTokenProvider(tokenStore, clientId = BuildConfig.GOOGLE_CLIENT_ID),
        )
        val db = PhotoDatabase.get(app)
        val runner = GooglePhotosImportRunner(
            app, db, importer, localConnector, albumStore, PhotoRepository(db),
            onStatus = { text -> setProgress(workDataOf(KEY_STATUS to text)) },
        )

        try {
            if (!runner.pollUntilPicked(sessionId, pollIntervalMs, timeoutMs)) {
                runCatching { importer.deleteSession(sessionId) }
                return@withContext Result.failure(
                    workDataOf(KEY_ERROR to "Picker timed out — try again"),
                )
            }
            bringAppToFront()
            Result.success(workDataOf(KEY_SUMMARY to runner.runImport(sessionId)))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("PhotoHub", "Google Photos import failed", e)
            Result.failure(workDataOf(KEY_ERROR to "Import failed: ${e.message}"))
        }
    }

    /**
     * The user just tapped Done in the picker, which GalleryScreen opened as a Custom
     * Tab inside Photomingo's task. Relaunching MainActivity with CLEAR_TOP pops that
     * tab and lands the user back in the gallery, import already running. Android's
     * background-start rules allow this because our activity is in the foreground
     * task's back stack; if the user has since gone elsewhere (home, another app),
     * the start is silently dropped and onResume's poke covers the return instead.
     */
    private fun bringAppToFront() {
        val intent = Intent(applicationContext, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        runCatching { applicationContext.startActivity(intent) }
            .onFailure { android.util.Log.w("PhotoHub", "Could not return to app after pick", it) }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo(): ForegroundInfo {
        val manager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Google Photos import",
                    NotificationManager.IMPORTANCE_LOW, // silent, no heads-up
                ),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_photomingo)
            .setContentTitle("Photomingo is importing from Google Photos")
            .setContentText("Waiting for your selection, then downloading")
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "gp-import"
        private const val NOTIFICATION_ID = 101
        const val WORK_NAME = "google-photos-import"
        const val KEY_SESSION_ID = "sessionId"
        const val KEY_POLL_INTERVAL_MS = "pollIntervalMs"
        const val KEY_TIMEOUT_MS = "timeoutMs"
        const val KEY_STATUS = "status"
        const val KEY_SUMMARY = "summary"
        const val KEY_ERROR = "error"

        /** Start an import for [sessionId], replacing any stale run. */
        fun enqueue(context: Context, sessionId: String, pollIntervalMs: Long, timeoutMs: Long) {
            val request = OneTimeWorkRequestBuilder<GooglePhotosImportWorker>()
                .setInputData(
                    workDataOf(
                        KEY_SESSION_ID to sessionId,
                        KEY_POLL_INTERVAL_MS to pollIntervalMs,
                        KEY_TIMEOUT_MS to timeoutMs,
                    ),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
