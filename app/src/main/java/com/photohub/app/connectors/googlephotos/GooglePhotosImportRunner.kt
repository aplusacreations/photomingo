package com.photohub.app.connectors.googlephotos

import android.app.Application
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.photohub.app.connectors.filenameCaptureMillis
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.data.AlbumStore
import com.photohub.app.data.GooglePhotosMetaEntity
import com.photohub.app.data.PhotoDatabase
import com.photohub.app.data.PhotoRepository
import com.photohub.app.data.computeDualContentHashes
import com.photohub.app.work.IndexWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import java.io.File

/**
 * The long-running half of the Google Photos import (poll the picker session, then
 * download / dedup / insert each picked item), extracted from GalleryViewModel so
 * GooglePhotosImportWorker can run it inside a foreground service — a viewModelScope
 * import dies the moment the app loses foreground (Data Saver cuts network while the
 * user is off picking in the browser; see STATUS #32/#37).
 *
 * [onStatus] receives user-facing progress lines ("Importing 3 of 12…").
 */
class GooglePhotosImportRunner(
    private val app: Application,
    private val db: PhotoDatabase,
    private val importer: GooglePhotosImporter,
    private val localConnector: LocalConnector,
    private val albumStore: AlbumStore,
    private val repo: PhotoRepository,
    private val onStatus: suspend (String) -> Unit,
) {

    /**
     * Poll the session until the user finishes picking, at the session's cadence.
     * Returns false on timeout. Runs with foreground-service network, so a failed
     * poll is a transient blip ("ask again later"), never an abort.
     */
    suspend fun pollUntilPicked(sessionId: String, pollIntervalMs: Long, timeoutMs: Long): Boolean {
        onStatus("Pick photos in the browser, then come back…")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val done = try {
                importer.isSelectionDone(sessionId)
            } catch (e: java.io.IOException) {
                android.util.Log.w("PhotoHub", "Picker poll failed, will retry", e)
                false
            }
            if (done) return true
            kotlinx.coroutines.delay(pollIntervalMs)
        }
        return false
    }

    /** Download, dedup, and insert every picked item. Returns the summary line. */
    suspend fun runImport(sessionId: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("Requires Android 10+")
        }

        var items = importer.listPickedItems(sessionId)
        val matcher = buildLocalMatcher()
        val dao = db.googlePhotosMetaDao()
        val cacheDir = app.cacheDir
        var imported = 0
        var already = 0
        var failed = 0
        var videos = 0
        var relisted = false
        val newBuckets = mutableSetOf<String>()

        var i = 0
        while (i < items.size) {
            yield() // cancellation point per item
            val item = items[i]
            onStatus("Importing ${i + 1} of ${items.size}…")
            if (!item.isImage) {
                videos++
                i++
                continue
            }
            val tmp = File(cacheDir, "gp_import_$i.tmp")
            try {
                importer.downloadOriginal(item, tmp)
                val (dropboxHash, qxh) = tmp.inputStream().use { computeDualContentHashes(it) }
                val hashes = listOf(dropboxHash, "qxh:$qxh")
                // Some picked items come back with no createTime — a camera filename
                // is the next-best capture time (else the photo sorts as brand-new).
                val takenAt = item.createTimeMillis ?: filenameCaptureMillis(item.filename)
                val matchedKey = matcher(hashes, takenAt, tmp.length(), item.filename)
                val key = if (matchedKey != null) {
                    already++
                    matchedKey
                } else {
                    takenAt?.let { ensureExifDate(tmp, it) }
                    val ins = localConnector.insertPhoto(item.filename, takenAt) { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    }
                    ins.bucketId?.let { newBuckets.add(it) }
                    imported++
                    "${LocalConnector.KEY}:i${ins.mediaId}"
                }
                // Per-item write: a cancelled import keeps the work already done.
                dao.upsertAll(listOf(GooglePhotosMetaEntity(key, System.currentTimeMillis())))
            } catch (e: GooglePhotosImporter.BaseUrlExpiredException) {
                if (!relisted) {
                    // baseUrls age out (~60 min): refresh them once and retry this item.
                    relisted = true
                    val fresh = importer.listPickedItems(sessionId).associateBy { it.id }
                    items = items.map { fresh[it.id] ?: it }
                    continue
                }
                failed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PhotoHub", "Google import failed for ${item.filename}", e)
                failed++
            } finally {
                tmp.delete()
            }
            i++
        }

        // A configured album selection won't include a brand-new Photomingo bucket.
        newBuckets.forEach { id ->
            albumStore.includedBucketIds()?.let { albumStore.setIncluded(it + id) }
        }
        if (imported > 0) {
            repo.refresh(localConnector)
            IndexWorker.enqueue(app)
        }
        importer.deleteSession(sessionId)

        val summary = buildList {
            add("Imported $imported")
            if (already > 0) add("$already already on device")
            if (videos > 0) add("$videos videos skipped")
            if (failed > 0) add("$failed failed")
        }.joinToString(", ")
        android.util.Log.i("PhotoHub", "Google Photos import done: $summary")
        return summary
    }

    /**
     * Stamp DateTimeOriginal into [file] when its EXIF carries no date. MediaStore
     * recomputes datetaken from the file's bytes on publish (discarding the insert's
     * DATE_TAKEN value, and rejecting later updates), so a dateless file — e.g. a
     * social-media download — can only get a capture date by carrying it itself.
     * Files that already have an EXIF date are left byte-identical.
     */
    private fun ensureExifDate(file: File, takenAtMillis: Long) {
        runCatching {
            val exif = ExifInterface(file)
            if (exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null) return
            val stamp = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(takenAtMillis))
            // Without OFFSET_TIME_ORIGINAL the media scanner only trusts an EXIF date
            // within ~1 day of the file's mtime — an old date on a fresh import would
            // be discarded. With it, the date is trusted unconditionally.
            val zone = java.time.ZoneId.systemDefault().rules
                .getOffset(java.time.Instant.ofEpochMilli(takenAtMillis))
            val offset = if (zone.totalSeconds == 0) "+00:00" else zone.id
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, stamp)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
            exif.setAttribute(ExifInterface.TAG_DATETIME, stamp)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
            exif.saveAttributes()
        }.onFailure {
            // Non-JPEG or unwritable format: the photo still imports, just dateless.
            android.util.Log.w("PhotoHub", "EXIF date stamp failed for ${file.name}", it)
        }
    }

    /**
     * Snapshot matcher against EXISTING local photos: byte hash first (either flavor),
     * then time+size (±1s) with the same comparable-hash veto the grouping applies,
     * then filename + capture time (±1s) with NO size check — Google serves
     * Storage-saver photos re-encoded, so bytes and size differ from the device
     * original even though it's the same photo.
     * Returns the matched photo's "local:i<id>" key, or null (= genuinely new).
     */
    private suspend fun buildLocalMatcher(): (List<String>, Long?, Long?, String) -> String? {
        val locals = db.photoDao().bySource(LocalConnector.KEY)
        val hashesByKey = db.contentHashDao().observeAll().first()
            .associate { r -> r.key to listOfNotNull(r.hash, r.qxh?.let { "qxh:$it" }) }
        val byHash = HashMap<String, String>()
        val byTime = HashMap<String, String>()
        val byNameTime = HashMap<String, String>()
        for (row in locals) {
            if (row.isVideo) continue
            val key = "${row.source}:${row.id}"
            hashesByKey[key]?.forEach { byHash[it] = key }
            val sec = (row.capturedAtMillis ?: row.sortMillis.takeIf { it > 0 })?.div(1000)
            val size = row.sizeBytes?.takeIf { it > 0 }
            if (sec != null && size != null) byTime.putIfAbsent("$sec:$size", key)
            if (sec != null && row.name.isNotBlank()) byNameTime.putIfAbsent("${row.name}:$sec", key)
        }
        return matcher@{ hashes, createMillis, sizeBytes, filename ->
            hashes.firstNotNullOfOrNull { byHash[it] }?.let { return@matcher it }
            val sec = createMillis?.div(1000) ?: return@matcher null
            val size = sizeBytes?.takeIf { it > 0 }
            if (size != null) {
                listOf("$sec:$size", "${sec - 1}:$size", "${sec + 1}:$size")
                    .firstNotNullOfOrNull { byTime[it] }
                    ?.takeIf { key ->
                        val theirs = hashesByKey[key].orEmpty()
                        hashes.none { h ->
                            theirs.any { t -> hashType(t) == hashType(h) && t != h }
                        }
                    }
                    ?.let { return@matcher it }
            }
            // Same name AND same capture second = the same photo, re-encoded. No hash
            // veto here: differing bytes is the premise of this tier.
            if (filename.isBlank()) return@matcher null
            listOf("$filename:$sec", "$filename:${sec - 1}", "$filename:${sec + 1}")
                .firstNotNullOfOrNull { byNameTime[it] }
        }
    }

    private fun hashType(h: String): String = if (h.startsWith("qxh:")) "qxh" else "dropbox"
}
