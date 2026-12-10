package com.photohub.app.data

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.dropbox.DropboxConnector
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.onedrive.OneDriveConnector
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.pcloud.PCloudConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield

/**
 * The background library scans (EXIF device types, byte hashes, perceptual dHashes),
 * extracted from GalleryViewModel so IndexWorker can run them in a foreground-service
 * WorkManager job that survives screen-off / app-switch / Freecess / Data Saver —
 * running them in viewModelScope required babysitting the app into the foreground.
 *
 * All scans are incremental and idempotent: results persist in Room, done work is
 * skipped, and transient failures stay retryable, so callers may run them as often
 * as they like.
 */
class LibraryScanner(
    context: Context,
    private val db: PhotoDatabase,
    private val connectors: Map<String, Connector>,
) {
    private val resolver = context.applicationContext.contentResolver

    /**
     * Read EXIF make/model for local photos we haven't inspected yet and cache the
     * classification. One-time cost per file (results persist across refreshes);
     * videos and unreadable files are recorded as null so they're never retried.
     */
    suspend fun scanDeviceTypes() {
        val dao = db.deviceMetaDao()
        val known = dao.knownKeys().toHashSet()
        val pending = db.photoDao().bySource(LocalConnector.KEY)
            .filter { "${it.source}:${it.id}" !in known }
        pending.chunked(SCAN_BATCH).forEach { batch ->
            yield()
            val rows = batch.map { row ->
                val type = if (row.isVideo || row.path == null) {
                    null
                } else {
                    runCatching {
                        resolver.openInputStream(Uri.parse(row.path))?.use { stream ->
                            val exif = ExifInterface(stream)
                            classifyDeviceType(
                                exif.getAttribute(ExifInterface.TAG_MAKE),
                                exif.getAttribute(ExifInterface.TAG_MODEL),
                            )
                        }
                    }.getOrNull()
                }
                DeviceMetaEntity("${row.source}:${row.id}", type)
            }
            dao.upsertAll(rows)
        }
    }

    /**
     * Compute BOTH cloud identity hashes (Dropbox content_hash + OneDrive
     * quickXorHash) for local photos we haven't hashed yet, in one read per file.
     * Heavier than the EXIF scan — full bytes, not a header — so results persist
     * forever in content_hash; unreadable files store null and are never retried.
     * Grouping upgrades tile-by-tile as batches land.
     */
    suspend fun scanContentHashes() {
        val dao = db.contentHashDao()
        val known = dao.knownKeys().toHashSet()
        val localConn = connectors[LocalConnector.KEY] as? LocalConnector ?: return
        val pending = db.photoDao().bySource(LocalConnector.KEY)
            .filter { "${it.source}:${it.id}" !in known }
        pending.chunked(HASH_BATCH).forEach { batch ->
            yield()
            val rows = batch.map { row ->
                val pair = row.path?.let { path ->
                    runCatching {
                        // originalUri: unredacted bytes, else GPS photos hash
                        // differently from their Dropbox twins (see LocalConnector).
                        resolver.openInputStream(localConn.originalUri(Uri.parse(path)))
                            ?.use { computeDualContentHashes(it) }
                    }.getOrNull()
                }
                ContentHashEntity("${row.source}:${row.id}", pair?.first, pair?.second)
            }
            // Not upsertAll: a plain upsert would clobber any dhash already written.
            dao.setByteHashes(rows)
        }
    }

    /**
     * Compute perceptual dHashes for the photos where they can actually merge a group:
     * non-video items whose FILENAME or CAPTURE SECOND (±1s) exists in another source
     * without a shared byte hash — i.e. probable re-encoded copies (one cloud stores
     * re-encoded bytes, so hash and time+size tiers can never match them). Everything
     * else is skipped, so the scan touches thousands of small thumbnails, not the
     * whole library.
     * Local candidates decode from disk; Dropbox candidates fetch batched thumbnails
     * (25/call); OneDrive candidates fetch one small thumbnail each. Results persist
     * in content_hash.dhash ("" = undecodable, never retried; transient network
     * failures leave null and retry on a later scan).
     *
     * @return the number of candidates left unhashed by transient failures (0 = fully
     *   converged) so the caller can decide to retry.
     */
    suspend fun scanDHashes(): Int {
        val dao = db.contentHashDao()
        val all = db.photoDao().all().filter { !it.isVideo && it.name.isNotBlank() }
        val hashRows = dao.observeAll().first()
        val scannedHashes = hashRows.associate { r ->
            r.key to listOfNotNull(r.hash, r.qxh?.let { "qxh:$it" })
        }
        val done = dao.dhashKnownKeys().toHashSet()

        fun hashesOf(row: PhotoEntity): List<String> =
            row.contentHash?.let { listOf(it) } ?: scannedHashes["${row.source}:${row.id}"].orEmpty()

        // Candidates, union of two rules (both mean "probable re-encoded copy" —
        // byte-identical pairs group without dHash):
        //  - same name in >=2 sources, and this copy shares no byte hash with any
        //    same-name copy in another source;
        //  - some OTHER-source item within ±1s of capture time is byte-unrelated to
        //    this one — catches RENAMED re-encodes (Dropbox camera uploads:
        //    "2018-03-02 18.33.50.jpg" vs local "20180302_183350.jpg").
        //    "Byte-unrelated" uses a union-find over byte hashes, because the two
        //    clouds' hash types are incomparable: a local copy carries both types
        //    and bridges its cloud twins into one component, so already-groupable
        //    pairs aren't fetched. Same-size neighbors are skipped (tier 2 merges
        //    or vetoes those), and both sides must already carry a byte hash, else
        //    every not-yet-byte-scanned local file would flood the candidate list
        //    (the byte scan runs first in IndexWorker).
        val nameCandidates = all.groupBy { it.name.lowercase() }
            .values
            .asSequence()
            .filter { rows -> rows.distinctBy { it.source }.size >= 2 }
            .flatMap { rows ->
                rows.filter { row ->
                    val mine = hashesOf(row)
                    rows.none { other ->
                        other.source != row.source && hashesOf(other).any { it in mine }
                    }
                }
            }
        fun secOf(row: PhotoEntity): Long? =
            (row.capturedAtMillis ?: row.sortMillis.takeIf { it > 0 })?.div(1000)
        val parent = HashMap<String, String>()
        fun find(key: String): String {
            var root = key
            while (true) root = parent[root] ?: break
            var cur = key
            while (cur != root) {
                val next = parent.getValue(cur)
                parent[cur] = root
                cur = next
            }
            return root
        }
        for (row in all) {
            val me = "i:${row.source}:${row.id}"
            hashesOf(row).forEach { h ->
                val ra = find(me)
                val rb = find("h:$h")
                if (ra != rb) parent[ra] = rb
            }
        }
        val bySec = HashMap<Long, MutableList<PhotoEntity>>()
        for (row in all) secOf(row)?.let { bySec.getOrPut(it) { mutableListOf() }.add(row) }
        val timeCandidates = all.asSequence().filter { row ->
            val sec = secOf(row) ?: return@filter false
            if (hashesOf(row).isEmpty()) return@filter false
            val myComp = find("i:${row.source}:${row.id}")
            (sec - 1..sec + 1).any { s ->
                bySec[s].orEmpty().any { other ->
                    other.source != row.source &&
                        other.sizeBytes != row.sizeBytes &&
                        hashesOf(other).isNotEmpty() &&
                        find("i:${other.source}:${other.id}") != myComp
                }
            }
        }
        // Newest first (within each source): recent photos are what's on screen,
        // so their merges should land in the first minutes of a long first scan.
        val candidates = (nameCandidates + timeCandidates)
            .distinctBy { "${it.source}:${it.id}" }
            .filter { "${it.source}:${it.id}" !in done }
            .sortedByDescending { it.capturedAtMillis ?: it.sortMillis }
            .toList()
        if (candidates.isEmpty()) return 0
        android.util.Log.i("PhotoHub", "dHash scan: ${candidates.size} candidates")
        var transientFailures = 0

        val bySource = candidates.groupBy { it.source }
        val existingKeys = hashRows.mapTo(HashSet()) { it.key }

        // Local: decode from disk. Only rows the byte scan already created are
        // written (updateDhash is a no-op otherwise — see ContentHashDao docs).
        bySource[LocalConnector.KEY]?.forEach { row ->
            yield()
            val key = "${row.source}:${row.id}"
            if (key !in existingKeys) {
                transientFailures++ // byte scan first; retry later
                return@forEach
            }
            val dh = row.path?.let { path ->
                runCatching {
                    decodeForDHash(resolver, Uri.parse(path))
                        ?.let(::computeDHash)
                }.onFailure {
                    android.util.Log.w("PhotoHub", "dHash: local decode failed for ${row.name}", it)
                }.getOrNull()
            }
            if (dh == null) {
                android.util.Log.w("PhotoHub", "dHash: no hash for local ${row.name}")
            }
            dao.updateDhash(key, dh ?: "")
        }

        // Dropbox: batched small thumbnails.
        (connectors[DropboxAuth.KEY] as? DropboxConnector)
            ?.takeIf { it.isConnected() }
            ?.let { conn ->
                bySource[DropboxAuth.KEY].orEmpty().chunked(DropboxConnector.THUMBNAIL_BATCH_MAX).forEach { batch ->
                    yield()
                    val thumbs = try {
                        conn.fetchThumbnails(batch.map { it.id })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("PhotoHub", "dHash: Dropbox thumbnail batch failed", e)
                        transientFailures += batch.size // retry on a later scan
                        return@forEach
                    }
                    batch.forEach { row ->
                        val dh = thumbs[row.id]
                            ?.let(::decodeForDHash)
                            ?.let(::computeDHash)
                        // Null thumbnail = server can't render one; permanent.
                        dao.setCloudDhash("${row.source}:${row.id}", dh ?: "")
                    }
                }
            }

        // OneDrive: one small thumbnail per item.
        (connectors[OneDriveAuth.KEY] as? OneDriveConnector)
            ?.takeIf { it.isConnected() }
            ?.let { conn ->
                bySource[OneDriveAuth.KEY].orEmpty().forEach { row ->
                    yield()
                    try {
                        val dh = conn.fetchThumbnail(row.id)
                            ?.let(::decodeForDHash)
                            ?.let(::computeDHash)
                        dao.setCloudDhash("${row.source}:${row.id}", dh ?: "")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("PhotoHub", "dHash: OneDrive thumbnail failed for ${row.name}", e)
                        transientFailures++ // leave null, retry on a later scan
                    }
                }
            }
        // pCloud: one small non-crop thumbnail per item, like OneDrive.
        (connectors[PCloudAuth.KEY] as? PCloudConnector)
            ?.takeIf { it.isConnected() }
            ?.let { conn ->
                bySource[PCloudAuth.KEY].orEmpty().forEach { row ->
                    yield()
                    try {
                        val dh = conn.fetchThumbnail(row.id, size = "128x128", crop = false)
                            ?.let(::decodeForDHash)
                            ?.let(::computeDHash)
                        dao.setCloudDhash("${row.source}:${row.id}", dh ?: "")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("PhotoHub", "dHash: pCloud thumbnail failed for ${row.name}", e)
                        transientFailures++ // leave null, retry on a later scan
                    }
                }
            }
        android.util.Log.i("PhotoHub", "dHash scan: done ($transientFailures transient failures)")
        return transientFailures
    }

    private companion object {
        const val SCAN_BATCH = 100
        const val HASH_BATCH = 25
    }
}
