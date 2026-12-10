package com.photohub.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Per-photo content-hash cache, filled by a background scan of local photos. One read
 * of each file computes BOTH cloud identity hashes: [hash] is Dropbox's content_hash
 * (hex) and [qxh] is OneDrive's quickXorHash (base64, stored raw — the "qxh:" grouping
 * namespace is added at read time). Kept separate from the photos table (full-replaced
 * on refresh) so each file is hashed exactly once. A null [hash] means "tried,
 * unreadable" (so it's never retried).
 *
 * [dhash] is the perceptual dHash (16-char hex, see DHash.kt), filled by its own
 * targeted scan — for CLOUD items too (their rows carry only a dhash; byte hashes for
 * clouds come from the listing itself). "" means "tried, undecodable" (never retried);
 * null means not yet attempted.
 */
@Entity(tableName = "content_hash")
data class ContentHashEntity(
    @PrimaryKey val key: String, // "source:id"
    val hash: String?,
    val qxh: String? = null,
    val dhash: String? = null,
)

@Dao
interface ContentHashDao {

    @Query("SELECT * FROM content_hash")
    fun observeAll(): Flow<List<ContentHashEntity>>

    /**
     * Keys the scan may skip: unreadable files (hash IS NULL) and rows that already
     * have both hashes. Readable rows from before the qxh column re-scan (and pick up
     * both columns — the file must be re-read anyway).
     */
    @Query("SELECT `key` FROM content_hash WHERE hash IS NULL OR qxh IS NOT NULL")
    suspend fun knownKeys(): List<String>

    /** Keys the dHash scan may skip ("" = tried and undecodable, also skipped). */
    @Query("SELECT `key` FROM content_hash WHERE dhash IS NOT NULL")
    suspend fun dhashKnownKeys(): List<String>

    @Upsert
    suspend fun upsertAll(rows: List<ContentHashEntity>)

    /**
     * Set only the dhash column, preserving byte hashes. Returns 0 when no row exists
     * yet — for LOCAL keys the caller must NOT insert one (a row with a null [hash]
     * means "unreadable, never retry" to the byte scan, which would then skip the
     * file forever); the dHash scan just retries after the byte scan creates the row.
     */
    @Query("UPDATE content_hash SET dhash = :dhash WHERE `key` = :key")
    suspend fun updateDhash(key: String, dhash: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(rows: List<ContentHashEntity>)

    @Query("UPDATE content_hash SET hash = :hash, qxh = :qxh WHERE `key` = :key")
    suspend fun updateByteHashes(key: String, hash: String?, qxh: String?)

    /** Upsert byte hashes without clobbering a dhash the perceptual scan already wrote. */
    @Transaction
    suspend fun setByteHashes(rows: List<ContentHashEntity>) {
        insertIgnore(rows)
        rows.forEach { updateByteHashes(it.key, it.hash, it.qxh) }
    }

    /** Upsert a CLOUD item's dhash (cloud rows never carry byte hashes, so insert is safe). */
    @Transaction
    suspend fun setCloudDhash(key: String, dhash: String) {
        insertIgnore(listOf(ContentHashEntity(key, hash = null, qxh = null, dhash = dhash)))
        updateDhash(key, dhash)
    }
}
