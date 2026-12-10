package com.photohub.app.connectors

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Capture time embedded in common camera filenames, or null when the name carries
 * none. Used when a cloud's own timestamps are untrustworthy (OneDrive: file mtime
 * is the sync/upload moment for bulk-synced libraries, and Graph's takenDateTime
 * mislabels the camera's zone-less local time as UTC).
 *
 * Recognized (timestamp is the camera's local wall-clock unless noted):
 *  - Samsung:      20201014_164719.jpg (also "... 1.jpg" dedup suffixes)
 *  - Android OEMs: IMG_20201014_164719.jpg / VID_..., misc PREFIX_yyyyMMdd_HHmmss
 *  - Google Pixel: PXL_20201014_204719123.jpg — timestamp is UTC
 * Not parseable: iPhone's IMG_1234.jpg (sequence number, no timestamp).
 */
fun filenameCaptureMillis(name: String, nowMillis: Long = System.currentTimeMillis()): Long? {
    val g = TIMESTAMP.find(name)?.groupValues ?: return null
    val zone = if (name.startsWith("PXL_")) ZoneOffset.UTC else ZoneId.systemDefault()
    return runCatching {
        LocalDateTime.of(g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
            .atZone(zone).toInstant().toEpochMilli()
    }.getOrNull()?.takeIf { it in EARLIEST_PLAUSIBLE..(nowMillis + DAY_MS) }
}

/** yyyyMMdd_HHmmss (also -) not preceded by another digit; LocalDateTime validates ranges. */
private val TIMESTAMP = Regex("""(?:^|[^0-9])(20\d{2})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})""")

/** Digital-camera filenames predating 2000 don't exist in practice; reject garbage matches. */
private const val EARLIEST_PLAUSIBLE = 946_684_800_000L // 2000-01-01T00:00:00Z

private const val DAY_MS = 24 * 60 * 60 * 1000L
