package com.photohub.app.data

import android.content.Context
import com.photohub.app.connectors.local.LocalConnector

/** Configuration for the "not backed up" filter: which sources are primary vs. backup. */
data class FilterPreferences(
    val primarySource: String = LocalConnector.KEY,  // device is primary (always)
    val backupSources: Set<String> = emptySet(),     // clouds (Dropbox, OneDrive, etc.)
)

/**
 * Persists the gallery filter: which sources (connector keys) are shown, and which
 * local albums (MediaStore folder "buckets") are included. Absent = not configured
 * yet — all sources show, and the local connector applies a smart album default
 * (Camera + GoPro folders). Once the user edits a selection we store their choice.
 */
class AlbumStore(context: Context) {

    private val prefs = context.getSharedPreferences("photohub_albums", Context.MODE_PRIVATE)

    fun isConfigured(): Boolean = prefs.contains(KEY_INCLUDED)

    /** Included bucket ids, or null if the user hasn't configured a selection yet. */
    fun includedBucketIds(): Set<String>? =
        if (isConfigured()) prefs.getStringSet(KEY_INCLUDED, emptySet())?.toSet() else null

    fun setIncluded(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_INCLUDED, ids).apply()
    }

    /** Included source keys, or null if the user hasn't configured one yet (= all). */
    fun includedSources(): Set<String>? =
        if (prefs.contains(KEY_SOURCES)) prefs.getStringSet(KEY_SOURCES, emptySet())?.toSet() else null

    fun setIncludedSources(keys: Set<String>) {
        prefs.edit().putStringSet(KEY_SOURCES, keys).apply()
    }

    /** Enabled thumbnail badge keys, or null if not configured yet (= all badges on). */
    fun enabledBadges(): Set<String>? =
        if (prefs.contains(KEY_BADGES)) prefs.getStringSet(KEY_BADGES, emptySet())?.toSet() else null

    fun setEnabledBadges(keys: Set<String>) {
        prefs.edit().putStringSet(KEY_BADGES, keys).apply()
    }

    /** Current sort key; null if not configured yet (= default to date). */
    fun sortKey(): String? = prefs.getString(KEY_SORT, null)

    fun setSortKey(key: String) {
        prefs.edit().putString(KEY_SORT, key).apply()
    }

    /**
     * The "missing from" backup filter: a cloud connector key, [MISSING_FROM_ANY], or
     * null = off. Migrates the legacy "not backed up" boolean (= missing from any).
     */
    fun missingFrom(): String? = prefs.getString(KEY_MISSING_FROM, null)
        ?: MISSING_FROM_ANY.takeIf { prefs.getBoolean(KEY_NOT_BACKED_UP, false) }

    fun setMissingFrom(value: String?) {
        prefs.edit().apply {
            if (value == null) remove(KEY_MISSING_FROM) else putString(KEY_MISSING_FROM, value)
            remove(KEY_NOT_BACKED_UP) // legacy key superseded
        }.apply()
    }

    /**
     * Whether the manage-copies dialog may remove photos from this device (to the
     * system trash). Deliberately opt-in: off until enabled in Settings.
     */
    fun allowDeviceRemoval(): Boolean = prefs.getBoolean(KEY_DEVICE_REMOVAL, false)

    fun setAllowDeviceRemoval(value: Boolean) {
        prefs.edit().putBoolean(KEY_DEVICE_REMOVAL, value).apply()
    }

    /** Whether the first-launch tour has been shown (or skipped) on this install. */
    fun tutorialSeen(): Boolean = prefs.getBoolean(KEY_TUTORIAL_SEEN, false)

    fun setTutorialSeen() {
        prefs.edit().putBoolean(KEY_TUTORIAL_SEEN, true).apply()
    }

    /** Filter preferences (primary/backup sources for the "not backed up" filter). */
    fun filterPreferences(): FilterPreferences {
        val primary = prefs.getString(KEY_PRIMARY_SOURCE, LocalConnector.KEY) ?: LocalConnector.KEY
        val backupJson = prefs.getString(KEY_BACKUP_SOURCES, "")
        val backupSources = if (backupJson?.isEmpty() != false) emptySet()
        else backupJson.split(",").toSet()
        return FilterPreferences(primary, backupSources)
    }

    fun setFilterPreferences(prefs: FilterPreferences) {
        this.prefs.edit()
            .putString(KEY_PRIMARY_SOURCE, prefs.primarySource)
            .putString(KEY_BACKUP_SOURCES, prefs.backupSources.joinToString(","))
            .apply()
    }

    companion object {
        /** [missingFrom] sentinel: photo is missing from every connected cloud. */
        const val MISSING_FROM_ANY = "any"

        private const val KEY_INCLUDED = "included_bucket_ids"
        private const val KEY_SOURCES = "included_sources"
        private const val KEY_BADGES = "enabled_badges"
        private const val KEY_SORT = "sort_key"
        private const val KEY_NOT_BACKED_UP = "not_backed_up_only"
        private const val KEY_MISSING_FROM = "missing_from"
        private const val KEY_DEVICE_REMOVAL = "allow_device_removal"
        private const val KEY_PRIMARY_SOURCE = "primary_source"
        private const val KEY_BACKUP_SOURCES = "backup_sources"
        private const val KEY_TUTORIAL_SEEN = "tutorial_seen"
    }
}
