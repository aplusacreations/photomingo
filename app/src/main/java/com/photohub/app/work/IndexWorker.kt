package com.photohub.app.work

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.photohub.app.R
import com.photohub.app.connectors.DefaultConnectorFactory
import com.photohub.app.data.AlbumStore
import com.photohub.app.data.LibraryScanner
import com.photohub.app.data.PhotoDatabase
import com.photohub.app.data.TokenStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs the library scans (EXIF device types → byte hashes → perceptual dHashes) as a
 * foreground-service WorkManager job, so a first-install index survives screen-off,
 * app-switch, Samsung Freecess, and Data Saver — all of which kill viewModelScope
 * scans (the reason items #24/#32/#33/#36 each needed foreground babysitting).
 *
 * Enqueued as unique work (KEEP): triggers are cheap and frequent (app launch, every
 * refresh, app resume), and a running worker drains ALL pending work anyway. When the
 * dHash pass ends with transient failures (network cut mid-run), the worker retries
 * itself with backoff rather than waiting for the next trigger.
 */
class IndexWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Foreground promotion can be refused (e.g. app freshly backgrounded on 12+);
        // the scan still runs, just without the not-deferrable guarantee.
        runCatching { setForeground(foregroundInfo()) }
        val app = applicationContext as Application
        val tokenStore = TokenStore(app)
        val albumStore = AlbumStore(app)
        val connectors = DefaultConnectorFactory(app, tokenStore, albumStore).create()
        val scanner = LibraryScanner(app, PhotoDatabase.get(app), connectors)

        scanner.scanDeviceTypes()
        scanner.scanContentHashes()
        val remaining = scanner.scanDHashes()
        if (remaining > 0 && runAttemptCount < MAX_RETRIES) {
            android.util.Log.i("PhotoHub", "IndexWorker: $remaining left, retrying (attempt $runAttemptCount)")
            Result.retry()
        } else {
            Result.success()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo(): ForegroundInfo {
        val manager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Library indexing",
                    NotificationManager.IMPORTANCE_LOW, // silent, no heads-up
                ),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_photomingo)
            .setContentTitle("Photomingo is indexing photos")
            .setContentText("Fingerprinting your library for duplicate detection")
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "indexing"
        private const val NOTIFICATION_ID = 100
        private const val WORK_NAME = "library-index"
        private const val MAX_RETRIES = 6

        /** Kick the index job; a no-op when one is already queued or running. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<IndexWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
