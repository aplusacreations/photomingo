package com.photohub.app.ui

import android.app.Application
import android.content.IntentSender
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.photohub.app.BuildConfig
import com.photohub.app.connectors.Connector
import com.photohub.app.connectors.ConnectorFactory
import com.photohub.app.connectors.DefaultConnectorFactory
import com.photohub.app.connectors.PhotoItem
import com.photohub.app.connectors.dropbox.DropboxAuth
import com.photohub.app.connectors.dropbox.DropboxConnector
import com.photohub.app.connectors.dropbox.DropboxMissingScopeException
import com.photohub.app.connectors.getConnectorLoginLabel
import com.photohub.app.connectors.getConnectorTitle
import com.photohub.app.connectors.googlephotos.GooglePhotosAuth
import com.photohub.app.connectors.googlephotos.GooglePhotosImporter
import com.photohub.app.connectors.googlephotos.GooglePhotosTokenProvider
import com.photohub.app.connectors.local.Album
import com.photohub.app.connectors.local.LocalConnector
import com.photohub.app.connectors.onedrive.OneDriveAuth
import com.photohub.app.connectors.onedrive.OneDriveConnector
import com.photohub.app.connectors.pcloud.PCloudAuth
import com.photohub.app.connectors.pcloud.PCloudConnector
import com.photohub.app.connectors.webdav.WebDavConnector
import com.photohub.app.data.FilterPreferences
import com.photohub.app.data.AlbumStore
import com.photohub.app.data.ContentHashEntity
import com.photohub.app.data.DeviceMetaEntity
import com.photohub.app.data.DeviceTypes
import com.photohub.app.data.PhotoDatabase
import com.photohub.app.data.PhotoRepository
import com.photohub.app.data.TokenStore
import com.photohub.app.work.GooglePhotosImportWorker
import com.photohub.app.work.IndexWorker
import com.photohub.app.data.PhotoEntity
import com.photohub.app.data.classifyDeviceType
import com.photohub.app.data.computeDualContentHashes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * One gallery tile: a photo plus every source holding an identical copy. Copies are
 * matched on (timestamp second, byte size). The timestamp is the capture time when the
 * source exposes one, else the modified time: Dropbox's list_folder no longer returns
 * media_info/time_taken (deprecated Dec 2019), but camera uploads set client_modified
 * to the capture time — measured on this library, 6.9k of 7k same-size cross-source
 * pairs agree to the second (±1s covers source clock rounding). Burst shots in the
 * same second stay distinct via their differing file sizes.
 */
data class GalleryPhoto(
    val item: PhotoItem,
    /**
     * Every source's copy of this photo, keyed by connector key. Each copy carries its
     * resolved content hash when known (Dropbox natively, local from the hash scan), so
     * write features can check byte-identity per member before acting on it.
     */
    val copies: Map<String, PhotoItem>,
    /** EXIF-derived device type (see [classifyDeviceType]), when any copy has one cached. */
    val deviceType: String? = null,
    /**
     * Every identity hash known per copy (connector key -> hashes). Local copies can
     * carry both a Dropbox-style hash and a "qxh:" quickXorHash, so byte-identity with
     * either cloud is checked against the full list, not just [PhotoItem.contentHash].
     */
    val copyHashes: Map<String, List<String>> = emptyMap(),
    /** True when a local copy is known to also exist in Google Photos (Picker import). */
    val inGooglePhotos: Boolean = false,
) {
    val sources: Set<String> get() = copies.keys

    /** True when [source]'s copy provably shares bytes with some other source's copy. */
    fun hashConfirmedIdentical(source: String): Boolean {
        val mine = hashesOf(source)
        if (mine.isEmpty()) return false
        return copies.keys.any { other -> other != source && hashesOf(other).any { it in mine } }
    }

    private fun hashesOf(source: String): List<String> =
        copyHashes[source].orEmpty().ifEmpty { listOfNotNull(copies[source]?.contentHash) }
}

/**
 * One slot in the gallery grid: either a full-width date header or a photo tile.
 * [GridCell.Photo.index] is the photo's position in the flat [GalleryUiState.photos]
 * list, so the full-screen viewer's paging is unaffected by inserted headers.
 */
sealed interface GridCell {
    /** [key] is derived from the section's first photo so it stays unique and stable. */
    data class Header(val label: String, val key: String) : GridCell
    data class Photo(val photo: GalleryPhoto, val index: Int) : GridCell
}

/** Everything the gallery screen needs in one snapshot. */
data class GalleryUiState(
    val hasAnySource: Boolean = false,
    val photos: List<GalleryPhoto> = emptyList(),
    val cells: List<GridCell> = emptyList(),
    val refreshing: Boolean = false,
    val error: String? = null,
    val enabledBadges: Set<String> = ALL_BADGES,
    /**
     * False until the first grouping emission lands. The initial DB read + grouping
     * takes a beat on launch; without this the screen would flash "No photos found".
     */
    val loaded: Boolean = false,
)

/** Keys for the thumbnail badge toggles (sources use their connector key). */
const val BADGE_CAMERA = "camera"
val ALL_BADGES = setOf(
    LocalConnector.KEY,
    DropboxAuth.KEY,
    OneDriveAuth.KEY,
    PCloudAuth.KEY,
    WebDavConnector.KEY,
    GooglePhotosAuth.KEY,
    BADGE_CAMERA,
)

/** One source's row in the filter dialog. */
data class SourceOption(
    val key: String,
    val title: String,
    val included: Boolean,
)

/** One option in the backup-status popup's radio group. */
data class BackupOption(
    /** "" = off, [AlbumStore.MISSING_FROM_ANY], or a cloud connector key. */
    val key: String,
    val label: String,
    val selected: Boolean,
)

/** State for the backup-status popup (its own top-bar button, not the filter). */
data class BackupState(
    val visible: Boolean = false,
    val options: List<BackupOption> = emptyList(),
)

/**
 * State for the layered filter dialog: sources at the top level (Dropbox and other
 * clouds, this device), with the local album selection nested under the device source.
 */
data class FilterState(
    val visible: Boolean = false,
    val sources: List<SourceOption> = emptyList(),
    val albums: List<Album> = emptyList(),
    val selectedAlbums: Set<String> = emptySet(),
    val loadingAlbums: Boolean = false,
)

/** One badge's toggle on the settings page. */
data class BadgeOption(
    val key: String,
    val title: String,
    val enabled: Boolean,
)

/** Sort option in the sort popup. */
data class SortOption(
    val key: String,
    val label: String,
    val selected: Boolean,
)

/** State for the sort popup dialog. */
data class SortState(
    val visible: Boolean = false,
    val options: List<SortOption> = emptyList(),
)

/** One source's row in the manage-copies dialog. */
data class CopyRow(
    val key: String,
    val title: String,
    /** True when this source holds a copy (checkbox state). */
    val present: Boolean,
    /** An add/remove operation is running against this source. */
    val busy: Boolean = false,
    /** The last operation against this source failed. */
    val error: String? = null,
    /** Whether toggling is currently allowed. */
    val enabled: Boolean = true,
    /** Why the toggle is disabled (e.g. "Last copy"), shown under the title. */
    val hint: String? = null,
)

/** State for the manage-copies dialog (long-press on a tile). */
data class ManageCopiesState(
    val visible: Boolean = false,
    val photoName: String = "",
    val rows: List<CopyRow> = emptyList(),
    /** Source key awaiting removal confirmation, or null. */
    val confirmRemoveKey: String? = null,
    /** The session lacks files.content.write — offer a re-connect. */
    val needsDropboxReauth: Boolean = false,
)

/** One connector's entry on the settings page. */
data class ConnectorRow(
    val key: String,
    val title: String,
    val connected: Boolean,
    val accountName: String? = null,
    val canLogout: Boolean = false,
    val loginLabel: String = "Log in",
)

/**
 * Google Photos import state for the settings row. Not a photo source: the Picker API
 * only allows one-shot, user-picked imports, so this drives the import flow + badge.
 */
data class GooglePhotosState(
    val connected: Boolean = false,
    val accountName: String? = null,
    /** True from session creation until the import finishes or is cancelled. */
    val importing: Boolean = false,
    /** Progress or summary line under the row ("Importing 3 of 12…"). */
    val statusText: String? = null,
)

/** Group count + reclaimable bytes shown on the Settings "Review Duplicates" row. */
data class DuplicatesSummary(val groupCount: Int = 0, val reclaimableBytes: Long = 0)

/** One writable cloud's "N photos not backed up there yet" row on the Settings page. */
data class BackupTarget(val key: String, val title: String, val missingCount: Int)

/** One candidate in the bulk upload screen: a local photo missing from the target cloud. */
data class BulkUploadRow(
    val groupKey: String,
    val photo: GalleryPhoto,
    val sizeBytes: Long?,
    val selected: Boolean,
    val eligible: Boolean,
    val hint: String?,
)

/** State for the bulk upload screen (all photos missing from one chosen cloud). */
data class BulkUploadState(
    val visible: Boolean = false,
    val targetKey: String = "",
    val targetTitle: String = "",
    val rows: List<BulkUploadRow> = emptyList(),
    val selectedBytes: Long = 0,
    val running: Boolean = false,
    /** (done, total) while [running]. */
    val progress: Pair<Int, Int>? = null,
    val resultSummary: String? = null,
    /** (photo name, error message) for uploads that failed during the last batch. */
    val failures: List<Pair<String, String>> = emptyList(),
)

/**
 * State for the WebDAV server-setup dialog. Unlike the OAuth clouds there is no
 * browser round trip: the user types URL + credentials, we test with a Depth-0
 * PROPFIND, and save on success.
 */
data class WebDavSetupState(
    val visible: Boolean = false,
    /** A connection test is in flight (disables the Connect button). */
    val testing: Boolean = false,
    val error: String? = null,
)

/** State for the settings page. */
data class SettingsState(
    val visible: Boolean = false,
    val rows: List<ConnectorRow> = emptyList(),
    val badges: List<BadgeOption> = emptyList(),
    val allowDeviceRemoval: Boolean = false,
    val working: Boolean = false,
    val googlePhotos: GooglePhotosState = GooglePhotosState(),
    val duplicatesSummary: DuplicatesSummary = DuplicatesSummary(),
    val backupTargets: List<BackupTarget> = emptyList(),
)

/**
 * One source's row in a bulk-cleanup duplicate group. Unlike [CopyRow] (which acts
 * immediately on tap), [target] is a pending edit — nothing happens on-device until
 * the batch runs. Defaults to [present] so untouched rows are no-ops.
 */
data class DuplicateRow(
    val sourceKey: String,
    val title: String,
    val sizeBytes: Long?,
    val present: Boolean,
    val target: Boolean,
    /** Whether the pending change (add if !present, remove if present) is allowed. */
    val eligible: Boolean,
    val hint: String?,
)

/** One duplicate group in the bulk cleanup screen (a [GalleryPhoto] with 2+ copies). */
data class DuplicateGroupUi(
    val groupKey: String,
    val photo: GalleryPhoto,
    val rows: List<DuplicateRow>,
    /** Bytes freed by this group's pending removes (adds don't reclaim space). */
    val reclaimableBytes: Long,
)

/** State for the bulk duplicate cleanup screen. */
data class DuplicatesState(
    val visible: Boolean = false,
    val groups: List<DuplicateGroupUi> = emptyList(),
    val totalReclaimableBytes: Long = 0,
    val running: Boolean = false,
    /** (done, total) while [running]. */
    val progress: Pair<Int, Int>? = null,
    val resultSummary: String? = null,
    /** (photo name, error message) for ops that failed during the last batch. */
    val failures: List<Pair<String, String>> = emptyList(),
)

/** Quick bulk-select actions in the duplicate cleanup screen. */
sealed class DuplicatePreset {
    /**
     * Keep (or add) a copy on every source in [sourceKeys], dropping every other eligible
     * copy — e.g. {Dropbox, OneDrive} keeps both clouds and drops local where safe.
     */
    data class KeepOnly(val sourceKeys: Set<String>) : DuplicatePreset()

    /** Revert every pending edit back to each row's current [DuplicateRow.present] state. */
    object Reset : DuplicatePreset()
}

class GalleryViewModel(app: Application) : AndroidViewModel(app) {

    private val tokenStore = TokenStore(app)
    private val albumStore = AlbumStore(app)
    private val connectorFactory: ConnectorFactory = DefaultConnectorFactory(app, tokenStore, albumStore)
    private val connectors: Map<String, Connector> = connectorFactory.create()
    private val db = PhotoDatabase.get(app)
    private val repo = PhotoRepository(db)

    // Convenience accessors (used by auth flow and some existing code)
    private fun getConnector(key: String): Connector? = connectors[key]
    private val dropbox: Connector? get() = getConnector(DropboxAuth.KEY)
    private val local: Connector? get() = getConnector(LocalConnector.KEY)

    private val hasAnySource = MutableStateFlow(anyConnected())
    private val activeRefreshes = MutableStateFlow(0)

    // Declared above init, which already starts a refresh.
    /** In-flight Dropbox refresh, so switching accounts can stop it writing old rows. */
    private var dropboxRefresh: Job? = null
    private val error = MutableStateFlow<String?>(null)

    /** Shown sources (connector keys); null = no selection configured = show all. */
    private val includedSources = MutableStateFlow(albumStore.includedSources())

    /** Enabled thumbnail badges; null = not configured = all on. */
    private val enabledBadges = MutableStateFlow(albumStore.enabledBadges())

    /** Current sort key; null = not configured = default to date descending. */
    private val sortKey = MutableStateFlow(albumStore.sortKey())

    /** "Missing from" backup filter: cloud key, MISSING_FROM_ANY, or null = off. */
    private val missingFrom = MutableStateFlow(albumStore.missingFrom())

    /** key ("source:id") -> device type, from the background EXIF scan. */
    private val deviceMeta =
        db.deviceMetaDao().observeAll().map { rows ->
            rows.mapNotNull { r -> r.deviceType?.let { r.key to it } }.toMap()
        }

    /** Local keys known to also exist in Google Photos (Picker imports). */
    private val googleProvenance =
        db.googlePhotosMetaDao().observeAll().map { rows -> rows.map { it.key }.toSet() }

    /** Bundled per-photo metadata, keeping the grouping combine within its arity. */
    private val photoMeta =
        combine(deviceMeta, googleProvenance) { meta, gp -> meta to gp }

    /** Byte + perceptual hashes from the content_hash table, bundled for the combine. */
    private data class HashMeta(
        /**
         * key ("source:id") -> every identity hash the scan computed for that file:
         * Dropbox-style content hash plus OneDrive's quickXorHash ("qxh:"-namespaced).
         */
        val byteHashes: Map<String, List<String>>,
        /** key -> perceptual dHash (hex), local AND cloud items (from the dHash scan). */
        val dhashes: Map<String, String>,
    )

    private val hashMeta =
        db.contentHashDao().observeAll().map { rows ->
            val bytes = HashMap<String, List<String>>(rows.size)
            val dhs = HashMap<String, String>()
            rows.forEach { r ->
                val hs = listOfNotNull(r.hash, r.qxh?.let { "qxh:$it" })
                if (hs.isNotEmpty()) bytes[r.key] = hs
                r.dhash?.takeIf { it.isNotBlank() }?.let { dhs[r.key] = it }
            }
            HashMeta(bytes, dhs)
        }

    /** Display preferences bundled so the grouping combine stays within 5 flows. */
    private data class ViewPrefs(
        val included: Set<String>?,
        val sort: String?,
        val missingFrom: String?,
    )

    private val viewPrefs =
        combine(includedSources, sortKey, missingFrom) { included, sort, missing ->
            ViewPrefs(included, sort, missing)
        }

    // Filter + group off the main thread: with 50k+ rows the cross-source matching is
    // O(n) but not free, and it reruns on every index emission and filter change.
    private val groupedPhotos =
        combine(
            repo.photos,
            viewPrefs,
            photoMeta,
            hashMeta,
        ) { photos: List<PhotoItem>, prefs: ViewPrefs, (meta, gpKeys), hashes: HashMeta ->
            val missing = prefs.missingFrom
            val result = if (missing != null) {
                // Backed-up-ness is a group property, so group over ALL sources (the
                // source filter would fake gaps), THEN require: no copy in the target
                // cloud(s), and a copy in at least one included source (so the source
                // checkboxes still scope the question — e.g. OneDrive checked + missing
                // from Dropbox = "in OneDrive but not Dropbox"). Videos are skipped:
                // cloud listings are images-only, so a video may exist there unseen.
                val clouds = connectors.keys - LocalConnector.KEY
                val targets = if (missing == AlbumStore.MISSING_FROM_ANY) clouds else setOf(missing)
                photos.grouped(meta, hashes, gpKeys)
                    .filter { g ->
                        !g.item.isVideo &&
                            targets.none { it in g.sources } &&
                            (prefs.included == null || g.sources.any { it in prefs.included })
                    }
                    .sorted(prefs.sort)
            } else {
                photos.filter { prefs.included == null || it.source in prefs.included }
                    .grouped(meta, hashes, gpKeys)
                    .sorted(prefs.sort)
            }
            result to result.toCells(prefs.sort)
        }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<GalleryUiState> =
        combine(groupedPhotos, hasAnySource, activeRefreshes, error, enabledBadges) { (photos, cells), hasSource, active, err, badges ->
            GalleryUiState(hasSource, photos, cells, active > 0, err, badges ?: ALL_BADGES, loaded = true)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = GalleryUiState(hasAnySource = anyConnected()),
        )

    private val _filter = MutableStateFlow(FilterState())
    val filter: StateFlow<FilterState> = _filter.asStateFlow()

    private val _sort = MutableStateFlow(SortState())
    val sort: StateFlow<SortState> = _sort.asStateFlow()

    private val _backup = MutableStateFlow(BackupState())
    val backup: StateFlow<BackupState> = _backup.asStateFlow()

    private val _settings = MutableStateFlow(SettingsState())
    val settings: StateFlow<SettingsState> = _settings.asStateFlow()

    private val _webDavSetup = MutableStateFlow(WebDavSetupState())
    val webDavSetup: StateFlow<WebDavSetupState> = _webDavSetup.asStateFlow()

    /** Guided tour visibility: up on the first launch of an install, replayable from Settings. */
    private val _tutorial = MutableStateFlow(!albumStore.tutorialSeen())
    val tutorial: StateFlow<Boolean> = _tutorial.asStateFlow()

    // --- Manage copies (long-press source manager) state ---------------------

    /**
     * "source:id" keys of the long-pressed group's members. The dialog re-finds its
     * group in every photos emission by matching ANY member, so it stays correct as
     * refreshes re-shape the group; if every anchored copy disappears it just closes.
     */
    private val manageAnchors = MutableStateFlow<Set<String>>(emptySet())

    /** Per-source in-flight/failed operation state. */
    private data class OpState(val busy: Boolean = false, val error: String? = null)
    private val copyOps = MutableStateFlow<Map<String, OpState>>(emptyMap())

    private data class ManageExtras(
        val confirmRemove: String? = null,
        val needsDropboxReauth: Boolean = false,
    )
    private val manageExtras = MutableStateFlow(ManageExtras())

    /** Settings gate for removing photos from this device (off by default). */
    private val allowDeviceRemoval = MutableStateFlow(albumStore.allowDeviceRemoval())

    /** Pending system trash-consent request; the UI launches it and reports back. */
    private val _trashRequest = MutableStateFlow<IntentSender?>(null)
    val trashRequest: StateFlow<IntentSender?> = _trashRequest.asStateFlow()

    /**
     * Invoked by [onTrashResult] once the system consent dialog resolves. Single-photo
     * remove and bulk cleanup each install their own completion before setting
     * [_trashRequest], so both share one system-dialog round trip.
     */
    private var pendingTrashCompletion: ((granted: Boolean) -> Unit)? = null

    // --- Bulk duplicate cleanup state -----------------------------------------

    /** groupKey -> sourceKey -> target; only entries that differ from `present` (sparse). */
    private val duplicateTargets = MutableStateFlow<Map<String, Map<String, Boolean>>>(emptyMap())
    private val _duplicates = MutableStateFlow(DuplicatesState())
    val duplicates: StateFlow<DuplicatesState> = _duplicates.asStateFlow()
    private var duplicateCleanupJob: Job? = null

    // --- Bulk upload state (all local photos missing from one chosen cloud) --

    /** groupKey -> selected; only entries that differ from the default (== eligible). */
    private val bulkUploadSelection = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val _bulkUpload = MutableStateFlow(BulkUploadState())
    val bulkUpload: StateFlow<BulkUploadState> = _bulkUpload.asStateFlow()
    private var bulkUploadJob: Job? = null

    val manageCopies: StateFlow<ManageCopiesState> =
        combine(uiState, manageAnchors, copyOps, manageExtras, allowDeviceRemoval) { ui, anchors, ops, extras, allowRemoval ->
            buildManageState(ui.photos, anchors, ops, extras, allowRemoval)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = ManageCopiesState(),
        )

    // --- MediaStore observer: auto-refresh when photos/videos arrive ---------

    /**
     * Fires on any MediaStore change (new camera shot, screenshot, deletion, our own
     * inserts). Debounced: a burst of shots resets the timer instead of stacking
     * refreshes; the eventual refresh is a full re-list, so coalescing is lossless.
     */
    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scheduleLocalRefresh()
        }
    }

    private var localRefreshJob: Job? = null

    private fun scheduleLocalRefresh() {
        val localConn = getConnector(LocalConnector.KEY) ?: return
        if (!localConn.isConnected()) return
        localRefreshJob?.cancel()
        localRefreshJob = viewModelScope.launch {
            delay(MEDIA_REFRESH_DEBOUNCE_MS)
            refresh(localConn)
        }
    }

    init {
        refreshAll()
        // Catch up on any local photos indexed before the scans existed.
        enqueueIndexing()
        observeGpImportWork()
        app.contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver,
        )
        app.contentResolver.registerContentObserver(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver,
        )
    }

    override fun onCleared() {
        getApplication<Application>().contentResolver.unregisterContentObserver(mediaObserver)
    }

    /** Refresh every currently-connected source. */
    fun refreshAll() {
        connectors.values.filter { it.isConnected() }.forEach { refresh(it) }
    }

    /**
     * A saved filter lists only the sources connected when it was applied, so a source
     * connected later would stay hidden. Call this for new connections only: re-connecting
     * must not undo a source the user hid on purpose.
     */
    private fun showInFilter(key: String) {
        val included = includedSources.value ?: return // no saved filter = all shown
        if (key in included) return
        val updated = included + key
        albumStore.setIncludedSources(updated)
        includedSources.value = updated
    }

    fun onDropboxConnected(accountId: String?) {
        val dropboxConn = getConnector(DropboxAuth.KEY) ?: return
        hasAnySource.value = anyConnected()
        // A fresh grant carries all current scopes, including files.content.write.
        manageExtras.update { it.copy(needsDropboxReauth = false) }
        // A re-connect can pick a different account without logging out first. Unless it
        // is provably the same one, drop the previous account's label and photos now
        // rather than relying on the lookups below to succeed.
        val previousId = tokenStore.accountId(DropboxAuth.KEY)
        val sameAccount = accountId != null && accountId == previousId
        // Sessions from before ids were stored have only a label; those are re-connects.
        val newConnection = if (previousId != null) !sameAccount
        else tokenStore.accountName(DropboxAuth.KEY) == null
        if (newConnection) showInFilter(DropboxAuth.KEY)
        if (!sameAccount) {
            dropboxRefresh?.cancel()
            tokenStore.saveAccountName(DropboxAuth.KEY, null)
            tokenStore.saveAccountId(DropboxAuth.KEY, accountId)
        }
        refreshSettingsRows()
        fetchAccountName(DropboxAuth.KEY)
        viewModelScope.launch {
            if (!sameAccount) repo.clearSource(DropboxAuth.KEY)
            refresh(dropboxConn)
        }
    }

    fun onOneDriveConnected() {
        val oneDriveConn = getConnector(OneDriveAuth.KEY) ?: return
        hasAnySource.value = anyConnected()
        showInFilter(OneDriveAuth.KEY)
        refreshSettingsRows()
        fetchAccountName(OneDriveAuth.KEY)
        refresh(oneDriveConn)
    }

    /** PCloudRedirectActivity already stored the token; index and label the account. */
    fun onPCloudConnected() {
        val conn = getConnector(PCloudAuth.KEY) ?: return
        hasAnySource.value = anyConnected()
        showInFilter(PCloudAuth.KEY)
        refreshSettingsRows()
        fetchAccountName(PCloudAuth.KEY)
        refresh(conn)
    }

    // --- WebDAV setup (no OAuth: URL + credentials form, tested then saved) ---

    fun openWebDavSetup() {
        _webDavSetup.value = WebDavSetupState(visible = true)
    }

    fun dismissWebDavSetup() {
        _webDavSetup.value = WebDavSetupState()
    }

    /** Test the server with a Depth-0 PROPFIND; save credentials and connect on success. */
    fun submitWebDavSetup(url: String, username: String, password: String) {
        val conn = getConnector(WebDavConnector.KEY) as? WebDavConnector ?: return
        _webDavSetup.update { it.copy(testing = true, error = null) }
        viewModelScope.launch {
            val problem = conn.testConnection(url, username, password)
            if (problem != null) {
                _webDavSetup.update { it.copy(testing = false, error = problem) }
                return@launch
            }
            tokenStore.saveServerUrl(WebDavConnector.KEY, url.trim())
            tokenStore.saveUsername(WebDavConnector.KEY, username)
            // Basic-auth password lives in the encrypted access-token slot.
            tokenStore.saveAccessToken(WebDavConnector.KEY, password)
            tokenStore.saveAccountName(WebDavConnector.KEY, conn.accountLabel())
            _webDavSetup.value = WebDavSetupState()
            showInFilter(WebDavConnector.KEY)
            hasAnySource.value = anyConnected()
            refreshSettingsRows()
            refresh(conn)
        }
    }

    fun onLocalPermissionResult(granted: Boolean) {
        val localConn = getConnector(LocalConnector.KEY) ?: return
        hasAnySource.value = anyConnected()
        if (granted) showInFilter(LocalConnector.KEY)
        refreshSettingsRows()
        if (granted) refresh(localConn)
    }

    fun onAuthError(message: String) {
        error.value = message
    }

    // --- Filter (sources, then albums under the device source) ---------------

    fun openFilter() {
        val included = includedSources.value
        fun shown(key: String) = included == null || key in included
        val sources = buildList {
            connectors.forEach { (key, conn) ->
                if (conn.isConnected()) {
                    add(SourceOption(key, getConnectorTitle(key), shown(key)))
                }
            }
        }
        val localConn = getConnector(LocalConnector.KEY)
        _filter.value = FilterState(
            visible = true,
            sources = sources,
            loadingAlbums = localConn?.isConnected() == true,
        )
        if (localConn?.isConnected() == true) {
            viewModelScope.launch {
                val albums = (localConn as LocalConnector).albums()
                val selected = albumStore.includedBucketIds() ?: (localConn as LocalConnector).defaultSelection(albums)
                _filter.update {
                    it.copy(albums = albums, selectedAlbums = selected, loadingAlbums = false)
                }
            }
        }
    }

    fun toggleSource(key: String) {
        _filter.update { st ->
            st.copy(sources = st.sources.map { if (it.key == key) it.copy(included = !it.included) else it })
        }
    }

    fun toggleAlbum(id: String) {
        _filter.update { st ->
            val next = if (id in st.selectedAlbums) st.selectedAlbums - id else st.selectedAlbums + id
            st.copy(selectedAlbums = next)
        }
    }

    // --- Backup status (own top-bar popup; applies instantly like sort) -------

    fun openBackup() {
        _backup.value = BackupState(visible = true, options = backupOptions(missingFrom.value))
    }

    /** Radio-select a backup-status option ("" = off); persists immediately. */
    fun selectBackupOption(key: String) {
        val missing = key.takeIf { it.isNotEmpty() }
        albumStore.setMissingFrom(missing)
        missingFrom.value = missing
        _backup.update { it.copy(options = backupOptions(missing)) }
    }

    fun dismissBackup() {
        _backup.update { it.copy(visible = false) }
    }

    /** Options for the backup-status radio group ("" = off). */
    private fun backupOptions(selected: String?): List<BackupOption> {
        val clouds = connectors.filter { (key, conn) -> key != LocalConnector.KEY && conn.isConnected() }
        if (clouds.isEmpty()) return emptyList()
        return buildList {
            add(BackupOption("", "Off (show everything)", selected == null))
            add(
                BackupOption(
                    AlbumStore.MISSING_FROM_ANY,
                    "Missing from every cloud",
                    selected == AlbumStore.MISSING_FROM_ANY,
                ),
            )
            clouds.keys.forEach { key ->
                add(BackupOption(key, "Missing from ${getConnectorTitle(key)}", selected == key))
            }
        }
    }

    fun applyFilter() {
        val st = _filter.value
        val sources = st.sources.filter { it.included }.map { it.key }.toSet()
        albumStore.setIncludedSources(sources)
        includedSources.value = sources
        _filter.update { it.copy(visible = false) }
        // The album selection filters at listing time, so persist + re-list local.
        if (st.albums.isNotEmpty()) {
            albumStore.setIncluded(st.selectedAlbums)
            getConnector(LocalConnector.KEY)?.let { refresh(it) }
        }
    }

    fun dismissFilter() {
        _filter.update { it.copy(visible = false) }
    }

    // --- Sort -----------------------------------------------------------

    fun openSort() {
        _sort.value = SortState(
            visible = true,
            options = sortOptions(),
        )
    }

    fun toggleSort(key: String) {
        albumStore.setSortKey(key)
        sortKey.value = key
        _sort.update { it.copy(options = sortOptions()) }
    }

    fun dismissSort() {
        _sort.update { it.copy(visible = false) }
    }

    private fun sortOptions(): List<SortOption> {
        val current = sortKey.value ?: SORT_DATE
        return listOf(
            SortOption(SORT_DATE, "Date (newest first)", current == SORT_DATE),
            SortOption(SORT_NAME, "Name (A–Z)", current == SORT_NAME),
            SortOption(SORT_TYPE, "Type (Camera → Phone)", current == SORT_TYPE),
        )
    }

    // --- Settings -----------------------------------------------------------

    fun openSettings() {
        _settings.value = SettingsState(
            visible = true,
            rows = connectorRows(),
            badges = badgeOptions(),
            allowDeviceRemoval = allowDeviceRemoval.value,
            googlePhotos = googlePhotosState(),
            duplicatesSummary = duplicatesSummary(),
            backupTargets = backupTargets(),
        )
        // Backfill account names for sessions connected before they were cached.
        connectors.forEach { (key, conn) ->
            // Dropbox sessions from before account ids were stored also need a re-fetch.
            val incomplete = tokenStore.accountName(key) == null ||
                (key == DropboxAuth.KEY && tokenStore.accountId(key) == null)
            if (key != LocalConnector.KEY && conn.isConnected() && incomplete) {
                fetchAccountName(key)
            }
        }
    }

    fun dismissSettings() {
        _settings.update { it.copy(visible = false) }
    }

    // --- Guided tour --------------------------------------------------------

    fun openTutorial() {
        _tutorial.value = true
    }

    /** Skip, Back and "Get started" all land here: once dismissed it never auto-shows again. */
    fun dismissTutorial() {
        albumStore.setTutorialSeen()
        _tutorial.value = false
    }

    fun toggleBadge(key: String) {
        val current = enabledBadges.value ?: ALL_BADGES
        val next = if (key in current) current - key else current + key
        albumStore.setEnabledBadges(next)
        enabledBadges.value = next
        _settings.update { it.copy(badges = badgeOptions()) }
    }

    private fun badgeOptions(): List<BadgeOption> {
        val enabled = enabledBadges.value ?: ALL_BADGES
        return buildList {
            connectors.forEach { (key, _) ->
                add(BadgeOption(key, getConnectorTitle(key), key in enabled))
            }
            // Not a connector: provenance badge for photos imported via the Picker.
            add(BadgeOption(GooglePhotosAuth.KEY, "Google Photos", GooglePhotosAuth.KEY in enabled))
            add(BadgeOption(BADGE_CAMERA, "Camera photos", BADGE_CAMERA in enabled))
        }
    }

    fun toggleDeviceRemoval() {
        val next = !allowDeviceRemoval.value
        albumStore.setAllowDeviceRemoval(next)
        allowDeviceRemoval.value = next
        _settings.update { it.copy(allowDeviceRemoval = next) }
    }

    fun logoutConnector(key: String) {
        viewModelScope.launch {
            _settings.update { it.copy(working = true) }
            when (key) {
                DropboxAuth.KEY -> (getConnector(DropboxAuth.KEY) as? DropboxConnector)?.disconnect()
                OneDriveAuth.KEY -> (getConnector(OneDriveAuth.KEY) as? OneDriveConnector)?.disconnect()
                PCloudAuth.KEY -> (getConnector(PCloudAuth.KEY) as? PCloudConnector)?.disconnect()
                WebDavConnector.KEY -> (getConnector(WebDavConnector.KEY) as? WebDavConnector)?.disconnect()
                // Not a connector — no index rows to clear; provenance badges stay.
                GooglePhotosAuth.KEY -> tokenStore.clear(GooglePhotosAuth.KEY)
            }
            repo.clearSource(key)
            hasAnySource.value = anyConnected()
            _settings.update {
                it.copy(rows = connectorRows(), working = false, googlePhotos = googlePhotosState())
            }
        }
    }

    private fun fetchAccountName(key: String) {
        viewModelScope.launch {
            when (key) {
                DropboxAuth.KEY -> {
                    val conn = getConnector(DropboxAuth.KEY) as? DropboxConnector
                    conn?.fetchAccount()?.let { account ->
                        // Ignore a late answer for an account since switched or logged out.
                        val current = tokenStore.accountId(key)
                        if (!conn.isConnected() || (current != null && current != account.id)) return@let
                        tokenStore.saveAccountId(key, account.id)
                        tokenStore.saveAccountName(key, account.label)
                        refreshSettingsRows()
                    }
                }
                OneDriveAuth.KEY -> {
                    (getConnector(OneDriveAuth.KEY) as? OneDriveConnector)?.fetchAccountName()?.let { name ->
                        tokenStore.saveAccountName(key, name)
                        refreshSettingsRows()
                    }
                }
                PCloudAuth.KEY -> {
                    (getConnector(PCloudAuth.KEY) as? PCloudConnector)?.fetchAccountName()?.let { name ->
                        tokenStore.saveAccountName(key, name)
                        refreshSettingsRows()
                    }
                }
            }
        }
    }

    private fun refreshSettingsRows() {
        _settings.update { if (it.visible) it.copy(rows = connectorRows()) else it }
    }

    private fun connectorRows(): List<ConnectorRow> = buildList {
        connectors.forEach { (key, conn) ->
            val canLogout = key != LocalConnector.KEY  // Can't revoke runtime permissions
            add(
                ConnectorRow(
                    key = key,
                    title = getConnectorTitle(key),
                    connected = conn.isConnected(),
                    accountName = if (canLogout) tokenStore.accountName(key) else null,
                    canLogout = canLogout,
                    loginLabel = getConnectorLoginLabel(key),
                )
            )
        }
    }

    // --- Manage copies (long-press source manager) ---------------------------

    fun openManageCopies(photo: GalleryPhoto) {
        copyOps.value = emptyMap()
        manageExtras.value = ManageExtras()
        manageAnchors.value = photo.copies.map { (s, i) -> "$s:${i.id}" }.toSet()
    }

    fun dismissManageCopies() {
        manageAnchors.value = emptySet()
    }

    /** Checkbox tap: absent -> start a copy; present -> ask for removal confirmation. */
    fun toggleCopy(sourceKey: String) {
        val row = manageCopies.value.rows.firstOrNull { it.key == sourceKey } ?: return
        if (row.busy || !row.enabled) return
        if (row.present) {
            manageExtras.update { it.copy(confirmRemove = sourceKey) }
        } else {
            addCopy(sourceKey)
        }
    }

    fun cancelRemoveCopy() {
        manageExtras.update { it.copy(confirmRemove = null) }
    }

    fun confirmRemoveCopy() {
        val target = manageExtras.value.confirmRemove ?: return
        manageExtras.update { it.copy(confirmRemove = null) }
        removeCopy(target)
    }

    /** The gallery must resume the app's auth flow; called from the dialog's re-connect. */
    fun clearDropboxReauthFlag() {
        manageExtras.update { it.copy(needsDropboxReauth = false) }
    }

    /** Result of the system trash-consent dialog launched for [trashRequest]. */
    fun onTrashResult(granted: Boolean) {
        _trashRequest.value = null
        val completion = pendingTrashCompletion
        pendingTrashCompletion = null
        completion?.invoke(granted)
    }

    /** Single-photo Manage Copies flow's trash completion. */
    private fun finishSingleTrash(granted: Boolean) {
        if (granted) {
            viewModelScope.launch {
                try {
                    val localConn = getConnector(LocalConnector.KEY) ?: return@launch
                    repo.refresh(localConn)
                    setOp(LocalConnector.KEY, OpState())
                } catch (e: Exception) {
                    setOp(LocalConnector.KEY, OpState(error = e.message ?: "Refresh failed"))
                }
            }
        } else {
            setOp(LocalConnector.KEY, OpState()) // user declined: not an error, just clear busy
        }
    }

    private fun currentManagedPhoto(): GalleryPhoto? {
        val anchors = manageAnchors.value
        if (anchors.isEmpty()) return null
        return uiState.value.photos.firstOrNull { photo ->
            photo.copies.any { (s, i) -> "$s:${i.id}" in anchors }
        }
    }

    private fun setOp(key: String, op: OpState) {
        copyOps.update { it + (key to op) }
    }

    private fun addCopy(target: String) {
        val photo = currentManagedPhoto() ?: return
        setOp(target, OpState(busy = true))
        viewModelScope.launch {
            try {
                when (target) {
                    DropboxAuth.KEY -> uploadToDropbox(photo)
                    LocalConnector.KEY -> downloadToDevice(photo)
                    OneDriveAuth.KEY -> uploadToOneDrive(photo)
                    PCloudAuth.KEY -> uploadToPCloud(photo)
                    WebDavConnector.KEY -> uploadToWebDav(photo)
                    // Add other connectors here as they get write support
                }
                setOp(target, OpState())
            } catch (e: DropboxMissingScopeException) {
                manageExtras.update { it.copy(needsDropboxReauth = true) }
                setOp(target, OpState(error = e.message))
            } catch (e: Exception) {
                setOp(target, OpState(error = e.message ?: "Copy failed"))
            }
        }
    }

    private fun removeCopy(target: String) {
        val photo = currentManagedPhoto() ?: return
        setOp(target, OpState(busy = true))
        when (target) {
            DropboxAuth.KEY -> viewModelScope.launch {
                try {
                    (getConnector(DropboxAuth.KEY) as? DropboxConnector)?.delete(photo.copies.getValue(DropboxAuth.KEY).id)
                    getConnector(DropboxAuth.KEY)?.let { repo.refresh(it) }
                    setOp(target, OpState())
                } catch (e: DropboxMissingScopeException) {
                    manageExtras.update { it.copy(needsDropboxReauth = true) }
                    setOp(target, OpState(error = e.message))
                } catch (e: Exception) {
                    setOp(target, OpState(error = e.message ?: "Delete failed"))
                }
            }

            OneDriveAuth.KEY -> viewModelScope.launch {
                try {
                    (getConnector(OneDriveAuth.KEY) as? OneDriveConnector)?.delete(photo.copies.getValue(OneDriveAuth.KEY).id)
                    getConnector(OneDriveAuth.KEY)?.let { repo.refresh(it) }
                    setOp(target, OpState())
                } catch (e: Exception) {
                    setOp(target, OpState(error = e.message ?: "Delete failed"))
                }
            }

            PCloudAuth.KEY -> viewModelScope.launch {
                try {
                    (getConnector(PCloudAuth.KEY) as? PCloudConnector)?.delete(photo.copies.getValue(PCloudAuth.KEY).id)
                    getConnector(PCloudAuth.KEY)?.let { repo.refresh(it) }
                    setOp(target, OpState())
                } catch (e: Exception) {
                    setOp(target, OpState(error = e.message ?: "Delete failed"))
                }
            }

            WebDavConnector.KEY -> viewModelScope.launch {
                try {
                    (getConnector(WebDavConnector.KEY) as? WebDavConnector)?.delete(photo.copies.getValue(WebDavConnector.KEY).id)
                    getConnector(WebDavConnector.KEY)?.let { repo.refresh(it) }
                    setOp(target, OpState())
                } catch (e: Exception) {
                    setOp(target, OpState(error = e.message ?: "Delete failed"))
                }
            }

            LocalConnector.KEY -> {
                // System consent dialog; the row stays busy until onTrashResult.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val uri = Uri.parse(photo.copies.getValue(LocalConnector.KEY).path)
                    val pending = MediaStore.createTrashRequest(
                        getApplication<Application>().contentResolver,
                        listOf(uri),
                        true,
                    )
                    pendingTrashCompletion = ::finishSingleTrash
                    _trashRequest.value = pending.intentSender
                } else {
                    setOp(target, OpState(error = "Requires Android 11+"))
                }
            }
        }
    }

    private suspend fun uploadToDropbox(photo: GalleryPhoto) {
        uploadToDropboxRaw(photo)
        getConnector(DropboxAuth.KEY)?.let { repo.refresh(it) }
    }

    /** [uploadToDropbox] without the per-call refresh — bulk upload refreshes once at the end. */
    private suspend fun uploadToDropboxRaw(photo: GalleryPhoto) {
        val localConn = getConnector(LocalConnector.KEY) as? LocalConnector
            ?: throw IllegalStateException("Local connector unavailable")
        val dropboxConn = getConnector(DropboxAuth.KEY) as? DropboxConnector
            ?: throw IllegalStateException("Dropbox connector unavailable")

        val src = photo.copies[LocalConnector.KEY]
            ?: throw IllegalStateException("No device copy to upload")
        val size = src.sizeBytes
            ?: throw IllegalStateException("Unknown file size")
        val resolver = getApplication<Application>().contentResolver
        // originalUri: without it the uploaded copy would have its GPS EXIF stripped.
        val uri = localConn.originalUri(Uri.parse(src.path))
        val remoteHash = dropboxConn.upload(
            name = src.name.ifBlank { "photo.jpg" },
            sizeBytes = size,
            clientModifiedMillis = src.capturedAtMillis ?: src.sortMillis.takeIf { it > 0 },
        ) {
            resolver.openInputStream(uri)
                ?: throw java.io.IOException("Cannot read ${src.name}")
        }
        // Free integrity check: the server hashes what it received.
        if (src.contentHash != null && remoteHash != null && src.contentHash != remoteHash) {
            throw java.io.IOException("Upload verification failed (content hash mismatch)")
        }
    }

    private suspend fun uploadToOneDrive(photo: GalleryPhoto) {
        uploadToOneDriveRaw(photo)
        getConnector(OneDriveAuth.KEY)?.let { repo.refresh(it) }
    }

    /** [uploadToOneDrive] without the per-call refresh — bulk upload refreshes once at the end. */
    private suspend fun uploadToOneDriveRaw(photo: GalleryPhoto) {
        val localConn = getConnector(LocalConnector.KEY) as? LocalConnector
            ?: throw IllegalStateException("Local connector unavailable")
        val oneDriveConn = getConnector(OneDriveAuth.KEY) as? OneDriveConnector
            ?: throw IllegalStateException("OneDrive connector unavailable")

        val src = photo.copies[LocalConnector.KEY]
            ?: throw IllegalStateException("No device copy to upload")
        val size = src.sizeBytes
            ?: throw IllegalStateException("Unknown file size")
        val resolver = getApplication<Application>().contentResolver
        val uri = localConn.originalUri(Uri.parse(src.path))
        oneDriveConn.upload(
            name = src.name.ifBlank { "photo.jpg" },
            sizeBytes = size,
        ) {
            resolver.openInputStream(uri)
                ?: throw java.io.IOException("Cannot read ${src.name}")
        }
        // OneDrive returns quickXorHash which is different from our local content hash,
        // so we can't verify the upload this way yet. TODO: implement dual-hash support.
    }

    private suspend fun uploadToWebDav(photo: GalleryPhoto) {
        uploadToWebDavRaw(photo)
        getConnector(WebDavConnector.KEY)?.let { repo.refresh(it) }
    }

    /** [uploadToWebDav] without the per-call refresh — bulk upload refreshes once at the end. */
    private suspend fun uploadToWebDavRaw(photo: GalleryPhoto) {
        val localConn = getConnector(LocalConnector.KEY) as? LocalConnector
            ?: throw IllegalStateException("Local connector unavailable")
        val webDavConn = getConnector(WebDavConnector.KEY) as? WebDavConnector
            ?: throw IllegalStateException("WebDAV connector unavailable")

        val src = photo.copies[LocalConnector.KEY]
            ?: throw IllegalStateException("No device copy to upload")
        val size = src.sizeBytes
            ?: throw IllegalStateException("Unknown file size")
        val resolver = getApplication<Application>().contentResolver
        val uri = localConn.originalUri(Uri.parse(src.path))
        val uploadedId = webDavConn.upload(
            name = src.name.ifBlank { "photo.jpg" },
            sizeBytes = size,
        ) {
            resolver.openInputStream(uri)
                ?: throw java.io.IOException("Cannot read ${src.name}")
        }
        // WebDAV reports no content hash, so give the new copy its identity ourselves:
        // the uploaded bytes are the local file's, so its hashes are the local ones.
        recordRoundTripHashes(WebDavConnector.KEY, uploadedId, photo.copyHashes[LocalConnector.KEY].orEmpty()) {
            resolver.openInputStream(uri)
        }
    }

    private suspend fun uploadToPCloud(photo: GalleryPhoto) {
        uploadToPCloudRaw(photo)
        getConnector(PCloudAuth.KEY)?.let { repo.refresh(it) }
    }

    /** [uploadToPCloud] without the per-call refresh - bulk upload refreshes once at the end. */
    private suspend fun uploadToPCloudRaw(photo: GalleryPhoto) {
        val localConn = getConnector(LocalConnector.KEY) as? LocalConnector
            ?: throw IllegalStateException("Local connector unavailable")
        val pCloudConn = getConnector(PCloudAuth.KEY) as? PCloudConnector
            ?: throw IllegalStateException("pCloud connector unavailable")

        val src = photo.copies[LocalConnector.KEY]
            ?: throw IllegalStateException("No device copy to upload")
        val size = src.sizeBytes
            ?: throw IllegalStateException("Unknown file size")
        val resolver = getApplication<Application>().contentResolver
        val uri = localConn.originalUri(Uri.parse(src.path))
        val uploadedId = pCloudConn.upload(
            name = src.name.ifBlank { "photo.jpg" },
            sizeBytes = size,
        ) {
            resolver.openInputStream(uri)
                ?: throw java.io.IOException("Cannot read ${src.name}")
        }
        // pCloud's own checksum has no local counterpart (like WebDAV), so the copy's
        // identity comes from the bytes we just sent - the local file's hashes.
        recordRoundTripHashes(PCloudAuth.KEY, uploadedId, photo.copyHashes[LocalConnector.KEY].orEmpty()) {
            resolver.openInputStream(uri)
        }
    }

    /**
     * Store both identity hashes (Dropbox-style + quickXorHash) for a cloud item the
     * app just round-tripped, keyed by "<source>:<listing id>". Used for sources with
     * no comparable server hash (WebDAV, pCloud): without this row such a copy can only
     * group on time+size, which never matches an app upload (the server mtime is the
     * upload time, not the capture time). Prefers hashes already resolved for the
     * local copy; falls back to one read of the local bytes. Best-effort: on failure
     * the copy still lists, just ungrouped (as before round-trip hashing).
     */
    private suspend fun recordRoundTripHashes(
        sourceKey: String,
        itemId: String,
        localHashes: List<String>,
        open: () -> java.io.InputStream?,
    ) {
        try {
            val hex = localHashes.firstOrNull { !it.startsWith("qxh:") }
            val qxh = localHashes.firstOrNull { it.startsWith("qxh:") }?.removePrefix("qxh:")
            val (finalHex, finalQxh) = if (hex != null && qxh != null) hex to qxh else {
                withContext(Dispatchers.IO) { open()?.use { computeDualContentHashes(it) } } ?: return
            }
            db.contentHashDao().setByteHashes(
                listOf(ContentHashEntity("$sourceKey:$itemId", finalHex, finalQxh))
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("PhotoHub", "$sourceKey round-trip hash failed for $itemId", e)
        }
    }

    private suspend fun downloadToDevice(photo: GalleryPhoto) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("Requires Android 10+")
        }
        val localConn = getConnector(LocalConnector.KEY) as? LocalConnector
            ?: throw IllegalStateException("Local connector unavailable")

        // Any cloud copy will do as the download source (when several exist they're
        // interchangeable for this purpose); previously this was Dropbox-only, which
        // made "add to device" fail on OneDrive-only photos despite being offered.
        val (srcKey, src) = listOf(DropboxAuth.KEY, OneDriveAuth.KEY, PCloudAuth.KEY, WebDavConnector.KEY)
            .firstNotNullOfOrNull { key -> photo.copies[key]?.let { key to it } }
            ?: throw IllegalStateException("No cloud copy to download")
        val insert: (java.io.InputStream) -> LocalConnector.InsertedPhoto = { input ->
            localConn.insertPhoto(
                name = src.name.ifBlank { "photo.jpg" },
                takenAtMillis = src.capturedAtMillis ?: src.sortMillis.takeIf { it > 0 },
            ) { out -> input.copyTo(out) }
        }
        val inserted = when (srcKey) {
            DropboxAuth.KEY -> (getConnector(DropboxAuth.KEY) as? DropboxConnector
                ?: throw IllegalStateException("Dropbox connector unavailable")).download(src.id, insert)
            OneDriveAuth.KEY -> (getConnector(OneDriveAuth.KEY) as? OneDriveConnector
                ?: throw IllegalStateException("OneDrive connector unavailable")).download(src.id, insert)
            PCloudAuth.KEY -> (getConnector(PCloudAuth.KEY) as? PCloudConnector
                ?: throw IllegalStateException("pCloud connector unavailable")).download(src.id, insert)
            else -> (getConnector(WebDavConnector.KEY) as? WebDavConnector
                ?: throw IllegalStateException("WebDAV connector unavailable")).download(src.id, insert)
        }
        // A WebDAV/pCloud source has no comparable server hash, so the fresh device
        // copy could never group back with it: hash the bytes just written (identical
        // to the server's) and record them under the source id.
        if (srcKey == WebDavConnector.KEY || srcKey == PCloudAuth.KEY) {
            recordRoundTripHashes(srcKey, src.id, photo.copyHashes[srcKey].orEmpty()) {
                getApplication<Application>().contentResolver
                    .openInputStream(localConn.originalUri(inserted.uri))
            }
        }
        // A configured album selection won't include a brand-new Photomingo bucket —
        // add it, or the copy we just wrote would be invisible.
        inserted.bucketId?.let { id ->
            albumStore.includedBucketIds()?.let { albumStore.setIncluded(it + id) }
        }
        repo.refresh(localConn)
        enqueueIndexing() // hash the new file promptly so its identity confirms
    }

    private fun buildManageState(
        photos: List<GalleryPhoto>,
        anchors: Set<String>,
        ops: Map<String, OpState>,
        extras: ManageExtras,
        allowRemoval: Boolean,
    ): ManageCopiesState {
        if (anchors.isEmpty()) return ManageCopiesState()
        val photo = photos.firstOrNull { p -> p.copies.any { (s, i) -> "$s:${i.id}" in anchors } }
            ?: return ManageCopiesState()
        val rows = buildList {
            connectors.forEach { (key, conn) ->
                if (conn.isConnected()) {
                    add(copyRow(photo, key, getConnectorTitle(key), ops, allowRemoval))
                }
            }
        }
        return ManageCopiesState(
            visible = true,
            photoName = photo.item.name,
            rows = rows,
            confirmRemoveKey = extras.confirmRemove,
            needsDropboxReauth = extras.needsDropboxReauth,
        )
    }

    private fun copyRow(
        photo: GalleryPhoto,
        key: String,
        title: String,
        ops: Map<String, OpState>,
        allowRemoval: Boolean,
    ): CopyRow {
        val op = ops[key]
        val mine = photo.copies[key]
        val (enabled, hint) =
            if (mine != null) removalEligible(photo, key, allowRemoval) else additionEligible(photo, key)
        return CopyRow(
            key = key,
            title = title,
            present = mine != null,
            busy = op?.busy == true,
            error = op?.error,
            enabled = enabled && op?.busy != true,
            hint = hint,
        )
    }

    /**
     * Whether [key]'s existing copy of [photo] can safely be removed (never the last
     * copy, and only when another source provably holds the same bytes — a time+size
     * fallback match must not delete). hashConfirmedIdentical checks EVERY hash known
     * per copy, so a local file's quickXorHash can confirm identity with a OneDrive
     * copy. Shared by the single-photo Manage Copies dialog and bulk duplicate cleanup.
     */
    private fun removalEligible(photo: GalleryPhoto, key: String, allowDeviceRemoval: Boolean): Pair<Boolean, String?> {
        val others = photo.copies.filterKeys { it != key }.values
        val hashConfirmed = photo.hashConfirmedIdentical(key)
        return when {
            others.isEmpty() -> false to "Last copy"
            !hashConfirmed -> false to "Copies not yet verified identical"
            key == LocalConnector.KEY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
                false to "Requires Android 11+"
            key == LocalConnector.KEY && !allowDeviceRemoval -> false to "Enable removal in Settings"
            else -> true to null
        }
    }

    /**
     * Whether a copy of [photo] can be added to [key] (upload/download size and type
     * limits). Shared by the single-photo Manage Copies dialog and bulk duplicate
     * cleanup.
     */
    private fun additionEligible(photo: GalleryPhoto, key: String): Pair<Boolean, String?> = when (key) {
        DropboxAuth.KEY -> {
            val src = photo.copies[LocalConnector.KEY]
            when {
                photo.item.isVideo -> false to "Photos only for now"
                src == null -> false to null
                (src.sizeBytes ?: 0) > DropboxConnector.MAX_UPLOAD_BYTES -> false to "Too large to upload (over 150 MB)"
                else -> true to null
            }
        }
        OneDriveAuth.KEY -> {
            val src = photo.copies[LocalConnector.KEY]
            when {
                src == null -> false to null
                (src.sizeBytes ?: 0) > 200 * 1024 * 1024 -> false to "Too large to upload (over 200 MB)"
                else -> true to null
            }
        }
        PCloudAuth.KEY -> {
            val src = photo.copies[LocalConnector.KEY]
            when {
                src == null -> false to null
                (src.sizeBytes ?: 0) > PCloudConnector.MAX_UPLOAD_BYTES -> false to "Too large to upload (over 2 GB)"
                else -> true to null
            }
        }
        WebDavConnector.KEY -> {
            val src = photo.copies[LocalConnector.KEY]
            when {
                // The WebDAV listing is images-only (like the other clouds), so an
                // uploaded video would vanish from the gallery.
                photo.item.isVideo -> false to "Photos only for now"
                src == null -> false to null
                (src.sizeBytes ?: 0) > WebDavConnector.MAX_UPLOAD_BYTES -> false to "Too large to upload (over 500 MB)"
                else -> true to null
            }
        }
        LocalConnector.KEY -> when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> false to "Requires Android 10+"
            listOf(DropboxAuth.KEY, OneDriveAuth.KEY, PCloudAuth.KEY, WebDavConnector.KEY)
                .all { photo.copies[it] == null } -> false to null
            else -> true to null
        }
        else -> true to null
    }

    // --- Bulk duplicate cleanup -----------------------------------------------

    /** Actionable = 2+ copies AND at least one present source is byte-hash-confirmed
     *  identical with another — the same rail the single-photo dialog enforces. */
    private fun isActionableDuplicate(photo: GalleryPhoto): Boolean =
        photo.copies.size > 1 && photo.copies.keys.any { photo.hashConfirmedIdentical(it) }

    /** Cheap "up to X GB" estimate for the Settings row: assumes keeping just one
     *  copy per group (identical bytes -> identical size), not today's pending plan. */
    private fun duplicatesSummary(): DuplicatesSummary {
        val actionable = uiState.value.photos.filter(::isActionableDuplicate)
        val reclaimable = actionable.sumOf { photo ->
            val maxSize = photo.copies.values.mapNotNull { it.sizeBytes }.maxOrNull() ?: 0L
            maxSize * (photo.copies.size - 1)
        }
        return DuplicatesSummary(actionable.size, reclaimable)
    }

    private fun buildDuplicateGroups(
        photos: List<GalleryPhoto>,
        allowDeviceRemoval: Boolean,
        targets: Map<String, Map<String, Boolean>>,
    ): List<DuplicateGroupUi> = photos.filter(::isActionableDuplicate).map { photo ->
        val groupKey = "${photo.item.source}:${photo.item.id}"
        val groupTargets = targets[groupKey].orEmpty()
        val rows = connectors.filter { it.value.isConnected() }.map { (key, _) ->
            val present = photo.copies[key] != null
            val target = groupTargets[key] ?: present
            val (eligible, hint) = when {
                target == present -> true to null
                target && !present -> additionEligible(photo, key)
                else -> removalEligible(photo, key, allowDeviceRemoval)
            }
            DuplicateRow(
                sourceKey = key,
                title = getConnectorTitle(key),
                sizeBytes = photo.copies[key]?.sizeBytes,
                present = present,
                target = target,
                eligible = eligible,
                hint = hint,
            )
        }
        val reclaimable = rows.filter { it.present && !it.target }.sumOf { it.sizeBytes ?: 0L }
        DuplicateGroupUi(groupKey, photo, rows, reclaimable)
    }

    private fun refreshDuplicateGroups() {
        _duplicates.update { current ->
            val groups = buildDuplicateGroups(uiState.value.photos, allowDeviceRemoval.value, duplicateTargets.value)
            current.copy(groups = groups, totalReclaimableBytes = groups.sumOf { it.reclaimableBytes })
        }
    }

    fun openDuplicatesReview() {
        duplicateTargets.value = emptyMap()
        _duplicates.value = DuplicatesState(visible = true)
        refreshDuplicateGroups()
    }

    fun dismissDuplicatesReview() {
        _duplicates.update { it.copy(visible = false) }
    }

    /** Checkbox tap: edits the pending plan only, nothing runs until [runDuplicateCleanup]. */
    fun toggleDuplicateTarget(groupKey: String, sourceKey: String) {
        val group = _duplicates.value.groups.firstOrNull { it.groupKey == groupKey } ?: return
        val row = group.rows.firstOrNull { it.sourceKey == sourceKey } ?: return
        if (!row.eligible) return
        val newTarget = !row.target
        // Never let a group end up with zero copies targeted.
        if (!newTarget && group.rows.none { it.sourceKey != sourceKey && it.target }) return
        duplicateTargets.update { all ->
            val groupMap = all[groupKey].orEmpty()
            val updated = if (newTarget == row.present) groupMap - sourceKey else groupMap + (sourceKey to newTarget)
            if (updated.isEmpty()) all - groupKey else all + (groupKey to updated)
        }
        refreshDuplicateGroups()
    }

    /** Bulk-sets the pending plan across every listed group; per-row eligibility still applies. */
    fun applyDuplicatePreset(preset: DuplicatePreset) {
        when (preset) {
            DuplicatePreset.Reset -> duplicateTargets.value = emptyMap()
            is DuplicatePreset.KeepOnly -> {
                val updated = duplicateTargets.value.toMutableMap()
                for (group in _duplicates.value.groups) {
                    val keepable = preset.sourceKeys.all { key ->
                        val row = group.rows.firstOrNull { it.sourceKey == key }
                        row != null && (row.present || additionEligible(group.photo, key).first)
                    }
                    if (!keepable) continue // can't satisfy this preset here; leave the group untouched
                    val groupMap = mutableMapOf<String, Boolean>()
                    for (row in group.rows) {
                        val desired = row.sourceKey in preset.sourceKeys
                        if (desired == row.present) continue // sparse: no entry needed
                        val allowed = if (desired) additionEligible(group.photo, row.sourceKey).first
                        else removalEligible(group.photo, row.sourceKey, allowDeviceRemoval.value).first
                        if (allowed) groupMap[row.sourceKey] = desired
                    }
                    if (groupMap.isEmpty()) updated.remove(group.groupKey) else updated[group.groupKey] = groupMap
                }
                duplicateTargets.value = updated
            }
        }
        refreshDuplicateGroups()
    }

    /** Runs the pending plan: per group, adds before removes (never delete before the
     *  replacement copy is confirmed written), sequentially across the whole batch to
     *  avoid hammering Dropbox/OneDrive rate limits. */
    fun runDuplicateCleanup() {
        if (_duplicates.value.running) return
        val plan = _duplicates.value.groups.mapNotNull { g ->
            val adds = g.rows.filter { it.target && !it.present }
            val removes = g.rows.filter { !it.target && it.present }
            if (adds.isEmpty() && removes.isEmpty()) null else Triple(g, adds, removes)
        }
        if (plan.isEmpty()) return
        val total = plan.sumOf { (_, adds, removes) -> adds.size + removes.size }
        _duplicates.update { it.copy(running = true, progress = 0 to total, resultSummary = null, failures = emptyList()) }

        duplicateCleanupJob = viewModelScope.launch {
            var done = 0
            var addedCount = 0
            var removedCount = 0
            var reclaimed = 0L
            val failures = mutableListOf<Pair<String, String>>()
            val touchedCloud = mutableSetOf<String>()
            val localUrisToTrash = mutableListOf<Uri>()

            for ((group, adds, removes) in plan) {
                if (!isActive) break
                var groupOk = true
                for (row in adds) {
                    if (!isActive) break
                    try {
                        when (row.sourceKey) {
                            DropboxAuth.KEY -> { uploadToDropbox(group.photo); touchedCloud += DropboxAuth.KEY }
                            OneDriveAuth.KEY -> { uploadToOneDrive(group.photo); touchedCloud += OneDriveAuth.KEY }
                            PCloudAuth.KEY -> { uploadToPCloud(group.photo); touchedCloud += PCloudAuth.KEY }
                            WebDavConnector.KEY -> { uploadToWebDav(group.photo); touchedCloud += WebDavConnector.KEY }
                            LocalConnector.KEY -> downloadToDevice(group.photo)
                        }
                        addedCount++
                    } catch (e: Exception) {
                        failures += group.photo.item.name to (e.message ?: "Add failed")
                        groupOk = false
                    }
                    done++
                    _duplicates.update { it.copy(progress = done to total) }
                }
                if (!groupOk) continue // the replacement failed: don't strand this group at 0 copies

                for (row in removes) {
                    if (!isActive) break
                    when (row.sourceKey) {
                        DropboxAuth.KEY -> try {
                            (getConnector(DropboxAuth.KEY) as? DropboxConnector)
                                ?.delete(group.photo.copies.getValue(DropboxAuth.KEY).id)
                            touchedCloud += DropboxAuth.KEY
                            removedCount++
                        } catch (e: Exception) {
                            failures += group.photo.item.name to (e.message ?: "Delete failed")
                        }

                        OneDriveAuth.KEY -> try {
                            (getConnector(OneDriveAuth.KEY) as? OneDriveConnector)
                                ?.delete(group.photo.copies.getValue(OneDriveAuth.KEY).id)
                            touchedCloud += OneDriveAuth.KEY
                            removedCount++
                        } catch (e: Exception) {
                            failures += group.photo.item.name to (e.message ?: "Delete failed")
                        }

                        PCloudAuth.KEY -> try {
                            (getConnector(PCloudAuth.KEY) as? PCloudConnector)
                                ?.delete(group.photo.copies.getValue(PCloudAuth.KEY).id)
                            touchedCloud += PCloudAuth.KEY
                            removedCount++
                        } catch (e: Exception) {
                            failures += group.photo.item.name to (e.message ?: "Delete failed")
                        }

                        WebDavConnector.KEY -> try {
                            (getConnector(WebDavConnector.KEY) as? WebDavConnector)
                                ?.delete(group.photo.copies.getValue(WebDavConnector.KEY).id)
                            touchedCloud += WebDavConnector.KEY
                            removedCount++
                        } catch (e: Exception) {
                            failures += group.photo.item.name to (e.message ?: "Delete failed")
                        }

                        LocalConnector.KEY -> {
                            localUrisToTrash += Uri.parse(group.photo.copies.getValue(LocalConnector.KEY).path)
                            removedCount++ // corrected in finishBulkTrash if the user declines
                        }
                    }
                    done++
                    _duplicates.update { it.copy(progress = done to total) }
                }
                reclaimed += group.reclaimableBytes
            }

            // One refresh per touched cloud connector, not one per delete — Dropbox
            // still full-lists (STATUS #31), so per-item refresh would make a
            // several-hundred-item batch untenable.
            for (key in touchedCloud) {
                getConnector(key)?.let { repo.refresh(it) }
            }

            if (localUrisToTrash.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pendingTrashCompletion = { granted ->
                    finishBulkTrash(granted, addedCount, removedCount, reclaimed, failures)
                }
                _trashRequest.value = MediaStore.createTrashRequest(
                    getApplication<Application>().contentResolver,
                    localUrisToTrash,
                    true,
                ).intentSender
            } else {
                finalizeDuplicateCleanup(addedCount, removedCount, reclaimed, failures)
            }
        }
    }

    private fun finishBulkTrash(
        granted: Boolean,
        addedCount: Int,
        removedCount: Int,
        reclaimedBytes: Long,
        failures: List<Pair<String, String>>,
    ) {
        viewModelScope.launch {
            if (granted) {
                getConnector(LocalConnector.KEY)?.let { repo.refresh(it) }
                finalizeDuplicateCleanup(addedCount, removedCount, reclaimedBytes, failures)
            } else {
                finalizeDuplicateCleanup(addedCount, removedCount, reclaimedBytes, failures, localDeclined = true)
            }
        }
    }

    private fun finalizeDuplicateCleanup(
        addedCount: Int,
        removedCount: Int,
        reclaimedBytes: Long,
        failures: List<Pair<String, String>>,
        localDeclined: Boolean = false,
    ) {
        duplicateTargets.value = emptyMap()
        val summary = buildString {
            if (addedCount > 0) append("Added $addedCount")
            if (removedCount > 0) {
                if (isNotEmpty()) append(", ")
                append("removed $removedCount cop${if (removedCount == 1) "y" else "ies"}")
            }
            if (reclaimedBytes > 0) append(" (~${formatBytes(reclaimedBytes)} freed)")
            if (localDeclined) append(" — device trash was declined")
            if (isEmpty()) append("Nothing changed")
        }
        _duplicates.update { it.copy(running = false, progress = null, resultSummary = summary, failures = failures) }
        refreshDuplicateGroups()
    }

    fun cancelDuplicateCleanup() {
        duplicateCleanupJob?.cancel()
    }

    // --- Bulk upload (all local photos missing from one chosen cloud) --------

    /** Local photos with no copy on [targetKey] yet — upload candidates. */
    private fun missingLocalPhotos(photos: List<GalleryPhoto>, targetKey: String): List<GalleryPhoto> =
        photos.filter { it.copies[LocalConnector.KEY] != null && it.copies[targetKey] == null }

    private fun backupTargets(): List<BackupTarget> {
        val photos = uiState.value.photos
        return listOf(DropboxAuth.KEY, OneDriveAuth.KEY, PCloudAuth.KEY, WebDavConnector.KEY).mapNotNull { key ->
            val conn = getConnector(key) ?: return@mapNotNull null
            if (!conn.isConnected()) return@mapNotNull null
            // Same basis as the screen's "N missing" header (all missing, not just
            // upload-eligible ones) so the two numbers always agree.
            val missing = missingLocalPhotos(photos, key).size
            if (missing == 0) null else BackupTarget(key, getConnectorTitle(key), missing)
        }
    }

    fun openBulkUpload(targetKey: String) {
        bulkUploadSelection.value = emptyMap()
        _bulkUpload.value = BulkUploadState(
            visible = true,
            targetKey = targetKey,
            targetTitle = getConnectorTitle(targetKey),
        )
        refreshBulkUploadRows()
    }

    fun dismissBulkUpload() {
        _bulkUpload.update { it.copy(visible = false) }
    }

    private fun refreshBulkUploadRows() {
        val targetKey = _bulkUpload.value.targetKey
        if (targetKey.isEmpty()) return
        val selection = bulkUploadSelection.value
        val rows = missingLocalPhotos(uiState.value.photos, targetKey).map { photo ->
            val groupKey = "${photo.item.source}:${photo.item.id}"
            val (eligible, hint) = additionEligible(photo, targetKey)
            // Default: pre-check every eligible row so "bulk upload everything" is one tap.
            val selected = selection[groupKey] ?: eligible
            BulkUploadRow(groupKey, photo, photo.item.sizeBytes, selected, eligible, hint)
        }
        _bulkUpload.update {
            it.copy(rows = rows, selectedBytes = rows.filter { r -> r.selected }.sumOf { r -> r.sizeBytes ?: 0L })
        }
    }

    fun toggleBulkUploadRow(groupKey: String) {
        val row = _bulkUpload.value.rows.firstOrNull { it.groupKey == groupKey } ?: return
        if (!row.eligible) return
        bulkUploadSelection.update { it + (groupKey to !row.selected) }
        refreshBulkUploadRows()
    }

    /** "Select all" / "Select none" — only touches rows that are actually eligible. */
    fun setBulkUploadSelectAll(selectAll: Boolean) {
        bulkUploadSelection.value = _bulkUpload.value.rows
            .filter { it.eligible }
            .associate { it.groupKey to selectAll }
        refreshBulkUploadRows()
    }

    /** Uploads every selected row sequentially, refreshing the target connector once at the end. */
    fun runBulkUpload() {
        if (_bulkUpload.value.running) return
        val targetKey = _bulkUpload.value.targetKey
        val selected = _bulkUpload.value.rows.filter { it.selected && it.eligible }
        if (selected.isEmpty()) return
        _bulkUpload.update {
            it.copy(running = true, progress = 0 to selected.size, resultSummary = null, failures = emptyList())
        }
        bulkUploadJob = viewModelScope.launch {
            var done = 0
            var uploaded = 0
            val failures = mutableListOf<Pair<String, String>>()
            for (row in selected) {
                if (!isActive) break
                try {
                    when (targetKey) {
                        DropboxAuth.KEY -> uploadToDropboxRaw(row.photo)
                        OneDriveAuth.KEY -> uploadToOneDriveRaw(row.photo)
                        PCloudAuth.KEY -> uploadToPCloudRaw(row.photo)
                        WebDavConnector.KEY -> uploadToWebDavRaw(row.photo)
                    }
                    uploaded++
                } catch (e: Exception) {
                    failures += row.photo.item.name to (e.message ?: "Upload failed")
                }
                done++
                _bulkUpload.update { it.copy(progress = done to selected.size) }
            }
            // One refresh for the whole batch — Dropbox still full-lists (STATUS #31), so
            // refreshing after every single upload would make a several-hundred-item batch
            // (or, here, potentially thousands) untenable.
            getConnector(targetKey)?.let { repo.refresh(it) }
            bulkUploadSelection.value = emptyMap()
            _bulkUpload.update {
                it.copy(
                    running = false,
                    progress = null,
                    resultSummary = "Uploaded $uploaded of ${selected.size} photos" +
                        if (failures.isNotEmpty()) " (${failures.size} failed)" else "",
                    failures = failures,
                )
            }
            refreshBulkUploadRows()
        }
    }

    fun cancelBulkUpload() {
        bulkUploadJob?.cancel()
    }

    // --- Google Photos import (Picker API; one-way, not a connector) ----------

    private val gpTokenProvider =
        GooglePhotosTokenProvider(tokenStore, clientId = BuildConfig.GOOGLE_CLIENT_ID)
    private val gpImporter = GooglePhotosImporter(gpTokenProvider)
    private var gpImportJob: Job? = null
    private var gpSessionId: String? = null

    /** Picker URL for the UI to open in a browser tab; consume after launching. */
    private val _pickerUri = MutableStateFlow<String?>(null)
    val pickerUri: StateFlow<String?> = _pickerUri.asStateFlow()

    fun consumePickerUri() {
        _pickerUri.value = null
    }

    fun onAppResumed() {
        // Cheap catch-up: a no-op when the index worker is queued/running already.
        enqueueIndexing()
    }

    fun googlePhotosConnected(): Boolean =
        tokenStore.refreshToken(GooglePhotosAuth.KEY) != null ||
            tokenStore.accessToken(GooglePhotosAuth.KEY) != null

    private fun googlePhotosState(): GooglePhotosState =
        _settings.value.googlePhotos.copy(
            connected = googlePhotosConnected(),
            accountName = tokenStore.accountName(GooglePhotosAuth.KEY),
        )

    private fun setGpStatus(importing: Boolean, text: String?) {
        _settings.update {
            it.copy(googlePhotos = googlePhotosState().copy(importing = importing, statusText = text))
        }
    }

    /** Fresh sign-in finished; the user's intent was importing, so go straight there. */
    fun onGooglePhotosConnected(idToken: String?) {
        idToken?.let(::jwtEmail)?.let { tokenStore.saveAccountName(GooglePhotosAuth.KEY, it) }
        startGooglePhotosImport()
    }

    /** Email claim from Google's id_token (came straight off the TLS token exchange). */
    private fun jwtEmail(idToken: String): String? = runCatching {
        val payload = idToken.split(".").getOrNull(1) ?: return null
        val decoded = android.util.Base64.decode(
            payload,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP,
        )
        Json.parseToJsonElement(String(decoded, Charsets.UTF_8))
            .jsonObject["email"]?.jsonPrimitive?.content
    }.getOrNull()

    /**
     * Open a picker session, hand the URL to the UI, then hand the rest (poll until
     * picked, download/dedup/insert) to GooglePhotosImportWorker — a foreground
     * service, so it survives the user going off to the browser to pick (Data Saver
     * cuts a backgrounded app's network) or leaving mid-download. Progress and the
     * final summary flow back through observeGpImportWork().
     */
    fun startGooglePhotosImport() {
        if (!googlePhotosConnected()) return
        gpImportJob?.cancel()
        gpImportJob = viewModelScope.launch {
            try {
                setGpStatus(importing = true, "Opening Google Photos picker…")
                val session = gpImporter.createSession()
                gpSessionId = session.id
                _pickerUri.value = session.pickerUri
                GooglePhotosImportWorker.enqueue(
                    getApplication(), session.id, session.pollIntervalMs, session.timeoutMs,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PhotoHub", "Google Photos import failed", e)
                setGpStatus(false, "Import failed: ${e.message}")
            }
        }
    }

    /** Mirror the import worker's progress/result into the Settings row status. */
    private fun observeGpImportWork() {
        viewModelScope.launch {
            WorkManager.getInstance(getApplication<Application>())
                .getWorkInfosForUniqueWorkFlow(GooglePhotosImportWorker.WORK_NAME)
                .collect { infos ->
                    val info = infos.firstOrNull() ?: return@collect
                    when (info.state) {
                        WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED -> {
                            val text = info.progress.getString(GooglePhotosImportWorker.KEY_STATUS)
                                ?: "Pick photos in the browser, then come back…"
                            setGpStatus(importing = true, text)
                        }
                        // Terminal states apply only when we saw the import run in this
                        // process — a finished worker from a previous app run would
                        // otherwise resurrect its stale summary on every launch.
                        else -> if (_settings.value.googlePhotos.importing) {
                            val text = when (info.state) {
                                WorkInfo.State.SUCCEEDED ->
                                    info.outputData.getString(GooglePhotosImportWorker.KEY_SUMMARY)
                                WorkInfo.State.FAILED ->
                                    info.outputData.getString(GooglePhotosImportWorker.KEY_ERROR)
                                else -> "Import cancelled"
                            }
                            setGpStatus(importing = false, text)
                        }
                    }
                }
        }
    }

    fun cancelGooglePhotosImport() {
        gpImportJob?.cancel()
        gpImportJob = null
        setGpStatus(false, "Import cancelled")
        GooglePhotosImportWorker.cancel(getApplication())
        gpSessionId?.let { id -> viewModelScope.launch { runCatching { gpImporter.deleteSession(id) } } }
        gpSessionId = null
    }

    // --- Cross-source grouping ----------------------------------------------

    /** Collapse identical copies across sources into one [GalleryPhoto] per photo. */
    private fun List<PhotoItem>.grouped(
        meta: Map<String, String>,
        hashMeta: HashMeta,
        gpKeys: Set<String> = emptySet(),
    ): List<GalleryPhoto> {
        val hashes = hashMeta.byteHashes
        // LinkedHashMap keeps the incoming newest-first order.
        val groups = LinkedHashMap<String, Group>(size)
        val byHash = HashMap<String, String>(size) // content hash -> canonical key
        val byTime = HashMap<String, String>(size) // "sec:size"   -> canonical key
        // Tiers 3+4 (re-encoded copies): dHash indexes. Tier 3 keys on filename, tier 4
        // on capture second (name-independent — Dropbox camera uploads are RENAMED, so
        // re-encodes of them never share a name). Per-key lists are tiny, so hamming
        // comparison is a linear probe. dHash is deliberately NOT in copyHashes/hashes:
        // it suggests identity, never proves it, so it must not feed
        // hashConfirmedIdentical() (the removal rail) or the veto.
        val byNameDh = HashMap<String, MutableList<Pair<ULong, String>>>()
        val byTimeDh = HashMap<Long, MutableList<Pair<ULong, String>>>()
        // Absorbed group key -> survivor. Two groups can form before the item proving
        // them identical arrives (the two clouds' hash types are incomparable until a
        // local copy carrying both shows up), so merges leave stale index entries;
        // resolve() follows the alias chain (with path compression) instead of
        // rewriting every index on merge.
        val alias = HashMap<String, String>()

        fun resolve(key: String): String {
            var root = key
            while (true) root = alias[root] ?: break
            var cur = key
            while (cur != root) {
                val next = alias.getValue(cur)
                alias[cur] = root
                cur = next
            }
            return root
        }

        /** Fold [fromKey]'s group into [intoKey]'s — an item hash-matched both. */
        fun mergeGroups(intoKey: String, fromKey: String) {
            if (intoKey == fromKey) return
            val into = groups.getValue(intoKey)
            val from = groups.remove(fromKey) ?: return
            alias[fromKey] = intoKey
            // Keep preferring a local copy as the tile image (free thumbnail).
            if (LocalConnector.KEY !in into.copies) {
                from.copies[LocalConnector.KEY]?.let { into.item = it }
            }
            from.copies.forEach { (s, i) ->
                if (into.copies.putIfAbsent(s, i) == null) {
                    from.copyHashes[s]?.let { into.copyHashes[s] = it }
                }
            }
            into.hashes.addAll(from.hashes)
            if (into.deviceType == null) into.deviceType = from.deviceType
            if (from.inGooglePhotos) into.inGooglePhotos = true
        }

        for (raw in this) {
            val key = "${raw.source}:${raw.id}"
            // Cloud items carry their provider hash; local items get every hash the
            // scan computed (Dropbox-style + "qxh:" quickXorHash) so they can join a
            // group through either cloud's identity. The two are unioned: a cloud copy
            // the app round-tripped (WebDAV, pCloud) has its identity hashes recorded
            // under its key, and those must count even when the provider also reports
            // a hash of its own (pCloud's "pch:" checksum matches nothing else).
            val itemHashes = (listOfNotNull(raw.contentHash) + hashes[key].orEmpty()).distinct()
            // Carry a resolved hash on the copy itself (local items list with null).
            val p = if (itemHashes.isNotEmpty() && raw.contentHash == null) {
                raw.copy(contentHash = itemHashes.first())
            } else raw
            val type = meta[key]
            val times = timeKeys(p)
            val dhBits = if (p.isVideo) null else hashMeta.dhashes[key]?.toULongOrNull(16)
            val nameKey = p.name.lowercase().takeIf { it.isNotBlank() }
            val dhSec = if (dhBits != null) {
                (p.capturedAtMillis ?: p.sortMillis.takeIf { it > 0 })?.div(1000)
            } else null

            val canonical = itemHashes.firstNotNullOfOrNull { byHash[it]?.let(::resolve) }
                ?: times.firstNotNullOfOrNull { byTime[it]?.let(::resolve) }?.takeIf { c ->
                    val g = groups.getValue(c)
                    // A hash mismatch vetoes a time+size match: same second and same
                    // byte count but different bytes is two photos, not one. Only
                    // comparable hashes can veto — a quickXorHash vs a Dropbox-style
                    // hash says nothing either way.
                    itemHashes.none { h ->
                        g.hashes.any { gh -> hashType(gh) == hashType(h) && gh != h }
                    }
                }
                // Same filename + near-identical dHash = the same photo, re-encoded by
                // one service (byte hashes and sizes differ by definition, so the byte
                // veto doesn't apply — differing bytes is this tier's premise).
                ?: (if (nameKey != null && dhBits != null) {
                    byNameDh[nameKey]?.firstOrNull { (bits, _) ->
                        (bits xor dhBits).countOneBits() <= DHASH_MAX_HAMMING
                    }?.second?.let(::resolve)
                } else null)
                // Same capture second (±1) + near-identical dHash, name-independent —
                // catches re-encodes of RENAMED copies (Dropbox camera uploads). The
                // extra gate: never join a group that already has a copy from this
                // source, so same-source burst frames (same second, near-identical
                // scene) can't collapse and hide a distinct photo.
                ?: (if (dhBits != null && dhSec != null) {
                    (dhSec - 1..dhSec + 1).firstNotNullOfOrNull { s ->
                        byTimeDh[s]?.firstOrNull { (bits, c) ->
                            (bits xor dhBits).countOneBits() <= DHASH_MAX_HAMMING &&
                                p.source !in groups.getValue(resolve(c)).copies
                        }?.second?.let(::resolve)
                    }
                } else null)

            val fromGoogle = key in gpKeys
            if (canonical == null) {
                val newKey = itemHashes.firstOrNull() ?: times.firstOrNull() ?: key
                val g = Group(p, linkedMapOf(p.source to p), type, itemHashes.toMutableSet())
                if (itemHashes.isNotEmpty()) g.copyHashes[p.source] = itemHashes
                g.inGooglePhotos = fromGoogle
                groups[newKey] = g
                itemHashes.forEach { byHash[it] = newKey }
                times.firstOrNull()?.let { byTime.putIfAbsent(it, newKey) }
                if (nameKey != null && dhBits != null) {
                    byNameDh.getOrPut(nameKey) { mutableListOf() }.add(dhBits to newKey)
                }
                if (dhSec != null && dhBits != null) {
                    byTimeDh.getOrPut(dhSec) { mutableListOf() }.add(dhBits to newKey)
                }
            } else {
                val g = groups.getValue(canonical)
                // Prefer the local copy as the tile image: its thumbnail is free.
                if (p.source == LocalConnector.KEY) g.item = p
                if (g.copies.putIfAbsent(p.source, p) == null && itemHashes.isNotEmpty()) {
                    g.copyHashes[p.source] = itemHashes
                }
                if (g.deviceType == null) g.deviceType = type
                if (fromGoogle) g.inGooglePhotos = true
                itemHashes.forEach { h ->
                    when (val hit = byHash[h]?.let(::resolve)) {
                        null -> { g.hashes.add(h); byHash[h] = canonical }
                        canonical -> {} // already registered to this group
                        // This item matched two separately built groups (it carries
                        // both clouds' hash types): they're the same photo — merge,
                        // don't strand the second group as a duplicate tile.
                        else -> mergeGroups(canonical, hit)
                    }
                }
                times.firstOrNull()?.let { byTime.putIfAbsent(it, canonical) }
                if (nameKey != null && dhBits != null) {
                    val list = byNameDh.getOrPut(nameKey) { mutableListOf() }
                    if (list.none { it.first == dhBits && resolve(it.second) == canonical }) {
                        list.add(dhBits to canonical)
                    }
                }
                if (dhSec != null && dhBits != null) {
                    val list = byTimeDh.getOrPut(dhSec) { mutableListOf() }
                    if (list.none { it.first == dhBits && resolve(it.second) == canonical }) {
                        list.add(dhBits to canonical)
                    }
                }
            }
        }
        return groups.values.map {
            GalleryPhoto(it.item, it.copies.toMap(), it.deviceType, it.copyHashes.toMap(), it.inGooglePhotos)
        }
    }

    /** Mutable group under construction; becomes one [GalleryPhoto]. */
    private class Group(
        var item: PhotoItem,
        val copies: LinkedHashMap<String, PhotoItem>,
        var deviceType: String?,
        val hashes: MutableSet<String>,
        val copyHashes: HashMap<String, List<String>> = HashMap(),
        var inGooglePhotos: Boolean = false,
    )

    /** Sort the gallery according to the configured sort key. */
    private fun List<GalleryPhoto>.sorted(key: String?): List<GalleryPhoto> = when (key) {
        SORT_NAME -> this.sortedBy { it.item.name.lowercase() }
        SORT_TYPE -> this.sortedWith(
            compareBy<GalleryPhoto> { typeOrder(it.deviceType) }
                .thenByDescending { it.item.capturedAtMillis ?: it.item.sortMillis.takeIf { it > 0 } ?: 0 }
        )
        else -> this // SORT_DATE or null: already newest-first from the DB
    }

    /**
     * Flatten to grid cells, inserting a full-width day header at each date break.
     * Headers only apply to the date sort; other sorts render a flat grid.
     */
    private fun List<GalleryPhoto>.toCells(sort: String?): List<GridCell> {
        if (sort != null && sort != SORT_DATE) {
            return mapIndexed { i, p -> GridCell.Photo(p, i) }
        }
        val zone = ZoneId.systemDefault()
        val currentYear = LocalDate.now(zone).year
        val cells = ArrayList<GridCell>(size + size / 8)
        var lastLabel: String? = null
        forEachIndexed { i, photo ->
            val millis = photo.item.capturedAtMillis ?: photo.item.sortMillis
            val label = if (millis <= 0) {
                "No date"
            } else {
                val day = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
                if (day.year == currentYear) day.format(DAY_FORMAT) else day.format(DAY_YEAR_FORMAT)
            }
            if (label != lastLabel) {
                cells.add(GridCell.Header(label, "hdr:${photo.item.source}:${photo.item.id}"))
                lastLabel = label
            }
            cells.add(GridCell.Photo(photo, i))
        }
        return cells
    }

    private fun typeOrder(type: String?): Int = when (type) {
        DeviceTypes.CAMERA -> 0
        DeviceTypes.PHONE -> 1
        else -> 2 // Uncategorized (action cameras, drones, unknown)
    }

    /**
     * Hash algorithm namespace: "qxh:" = OneDrive quickXorHash, "pch:" = pCloud's
     * proprietary checksum, else Dropbox-style. The veto only compares hashes of
     * the same type, so a namespaced value can never contradict a different algorithm.
     */
    private fun hashType(h: String): String = when {
        h.startsWith("qxh:") -> "qxh"
        h.startsWith("pch:") -> "pch"
        else -> "dropbox"
    }

    /**
     * Time-identity candidates for the v1 fallback match, most likely first.
     * Empty when the photo lacks a usable timestamp or size.
     */
    private fun timeKeys(p: PhotoItem): List<String> {
        val sec = (p.capturedAtMillis ?: p.sortMillis.takeIf { it > 0 })?.div(1000)
            ?: return emptyList()
        val bytes = p.sizeBytes?.takeIf { it > 0 } ?: return emptyList()
        // Millis-vs-seconds rounding can land copies in adjacent seconds.
        return listOf("$sec:$bytes", "${sec - 1}:$bytes", "${sec + 1}:$bytes")
    }

    // --- Refresh plumbing ---------------------------------------------------

    private fun anyConnected(): Boolean = connectors.values.any { it.isConnected() }

    private fun refresh(connector: Connector) {
        val job = viewModelScope.launch {
            activeRefreshes.update { it + 1 }
            try {
                repo.refresh(connector)
                enqueueIndexing() // fresh rows may need EXIF/byte/perceptual hashing
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PhotoHub", "refresh ${connector.key} failed", e)
                error.value = e.message ?: "Failed to refresh ${connector.key}"
            } finally {
                activeRefreshes.update { it - 1 }
            }
        }
        if (connector.key == DropboxAuth.KEY) dropboxRefresh = job
    }

    // --- Background EXIF scan (fills device_meta for local photos) -----------

    /**
     * All library scans (EXIF device types, byte hashes, perceptual dHashes) run in
     * [com.photohub.app.work.IndexWorker] — a foreground-service WorkManager job that
     * survives screen-off/app-switch/Freecess/Data Saver, which viewModelScope scans
     * did not (see LibraryScanner). Safe to call often: unique work, KEEP policy.
     */
    private fun enqueueIndexing() = IndexWorker.enqueue(getApplication())


}

/**
 * Max differing dHash bits still considered the same photo (of 64). Re-encodes land
 * around 0–4 even across different thumbnail pipelines; distinct photos average ~32.
 * Only applies within same-filename or same-capture-second candidates, which keeps
 * collisions implausible (the residual risk — distinct burst frames of a static scene
 * shot the same second — is capped by the tier-4 same-source group gate).
 */
private const val DHASH_MAX_HAMMING = 5
private const val MEDIA_REFRESH_DEBOUNCE_MS = 2_000L

private const val SORT_DATE = "date"
private const val SORT_NAME = "name"
private const val SORT_TYPE = "type"

/** Date-break header labels: "Tue, Jul 15" this year, "Jul 15, 2025" otherwise. */
private val DAY_FORMAT = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault())
private val DAY_YEAR_FORMAT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault())
