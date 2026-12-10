package com.photohub.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        PhotoEntity::class,
        DeviceMetaEntity::class,
        ContentHashEntity::class,
        GooglePhotosMetaEntity::class,
    ],
    version = 10,
    exportSchema = false,
)
abstract class PhotoDatabase : RoomDatabase() {

    abstract fun photoDao(): PhotoDao

    abstract fun deviceMetaDao(): DeviceMetaDao

    abstract fun contentHashDao(): ContentHashDao

    abstract fun googlePhotosMetaDao(): GooglePhotosMetaDao

    companion object {
        @Volatile
        private var instance: PhotoDatabase? = null

        // Additive change: keep the photos index and the finished EXIF scan intact
        // (the destructive fallback would force a full re-list + re-scan).
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `content_hash` " +
                        "(`key` TEXT NOT NULL, `hash` TEXT, PRIMARY KEY(`key`))",
                )
            }
        }

        // v5 hashes were computed from MediaStore streams WITHOUT the
        // ACCESS_MEDIA_LOCATION permission, so Android redacted GPS EXIF and every
        // location-tagged photo hashed differently from its true bytes (12k+ false
        // mismatches vetoing merges on a real library). Wipe and re-scan via
        // setRequireOriginal; the schema itself is unchanged.
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DELETE FROM `content_hash`")
            }
        }

        // Additive: OneDrive's quickXorHash joins the Dropbox hash in content_hash.
        // Existing readable rows have qxh NULL and get re-scanned (the scan's skip
        // query only skips rows that already carry both hashes or are unreadable).
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `content_hash` ADD COLUMN `qxh` TEXT")
            }
        }

        // Additive: Google Photos import provenance side table.
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `google_photos_meta` " +
                        "(`key` TEXT NOT NULL, `importedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))",
                )
            }
        }

        // Additive: perceptual dHash joins the byte hashes in content_hash.
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `content_hash` ADD COLUMN `dhash` TEXT")
            }
        }

        // Repair: a bounds-decode bug marked every scanned local photo's dhash "" =
        // "undecodable, never retry" (BitmapFactory.decodeStream returns null by design
        // in inJustDecodeBounds mode). Cloud rows used a different code path and are
        // fine. Reset local rows to NULL so the fixed scan retries them once.
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE `content_hash` SET `dhash` = NULL " +
                        "WHERE `dhash` = '' AND `key` LIKE 'local:%'",
                )
            }
        }

        fun get(context: Context): PhotoDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PhotoDatabase::class.java,
                    "photohub.db",
                )
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                    // Pre-release: for schema jumps without an explicit migration the
                    // index is a rebuildable cache, so wipe and re-fetch rather than crash.
                    .fallbackToDestructiveMigration()
                    .build().also { instance = it }
            }
    }
}
