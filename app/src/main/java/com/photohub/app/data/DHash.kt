package com.photohub.app.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface

/**
 * Difference hash (dHash): a 64-bit perceptual fingerprint that survives re-encoding.
 * The image is reduced to a 9x8 grayscale grid by box-averaging (deterministic — no
 * platform-dependent bilinear sampling, so the same photo hashes the same whether it
 * came from a 96px OneDrive thumbnail, a 128px Dropbox thumbnail, or a local decode),
 * then each bit records whether a cell is brighter than its right neighbor.
 *
 * Byte hashes prove identity; dHash only suggests it. It is used exclusively as a
 * grouping tier for re-encoded copies (same filename, or same capture second, in two
 * sources with different bytes) and must never gate destructive operations.
 */

/** Grouping namespace prefix is NOT stored; the dhash column holds the raw hex. */
const val DHASH_HEX_LENGTH = 16

/** Compute the 64-bit dHash of [bitmap] as a 16-char hex string. */
fun computeDHash(bitmap: Bitmap): String {
    val grid = boxAverageLuminance(bitmap, DHASH_WIDTH, DHASH_HEIGHT)
    var bits = 0UL
    for (y in 0 until DHASH_HEIGHT) {
        for (x in 0 until DHASH_WIDTH - 1) {
            bits = bits shl 1
            if (grid[y * DHASH_WIDTH + x] > grid[y * DHASH_WIDTH + x + 1]) bits = bits or 1UL
        }
    }
    return bits.toString(16).padStart(DHASH_HEX_LENGTH, '0')
}

/** Bits differing between two dHash hex strings, or null when either fails to parse. */
fun dHashDistance(a: String, b: String): Int? {
    val ba = a.toULongOrNull(16) ?: return null
    val bb = b.toULongOrNull(16) ?: return null
    return (ba xor bb).countOneBits()
}

/**
 * Decode a small bitmap of a local photo for hashing, honoring EXIF orientation —
 * cloud thumbnails come pre-rotated, so an unrotated local decode of the same photo
 * would hash to a different (transposed) value. Returns null when undecodable.
 */
fun decodeForDHash(resolver: ContentResolver, uri: Uri): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    // decodeStream always returns null in bounds-only mode — success shows up in
    // [bounds], so only a null STREAM may bail out here.
    val boundsStream = resolver.openInputStream(uri) ?: return null
    boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize(maxOf(bounds.outWidth, bounds.outHeight), DECODE_TARGET_PX)
    }
    val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        ?: return null
    val orientation = runCatching {
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
    return applyOrientation(raw, orientation)
}

/** Decode fetched thumbnail bytes (already correctly rotated by the service). */
fun decodeForDHash(bytes: ByteArray): Bitmap? =
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

// --- Internals ---------------------------------------------------------------

private const val DHASH_WIDTH = 9
private const val DHASH_HEIGHT = 8

/** Local decode target: same ballpark as the cloud thumbnails being compared against. */
private const val DECODE_TARGET_PX = 128

private fun sampleSize(longestSide: Int, target: Int): Int {
    var sample = 1
    while (longestSide / (sample * 2) >= target) sample *= 2
    return sample
}

/**
 * Average luminance of each cell in a [w]x[h] grid laid over [bitmap]. Every source
 * pixel contributes to exactly one cell, so the reduction is independent of the input
 * resolution beyond ordinary quantization.
 */
private fun boxAverageLuminance(bitmap: Bitmap, w: Int, h: Int): DoubleArray {
    val bw = bitmap.width
    val bh = bitmap.height
    val pixels = IntArray(bw * bh)
    bitmap.getPixels(pixels, 0, bw, 0, 0, bw, bh)
    val sums = DoubleArray(w * h)
    val counts = IntArray(w * h)
    for (y in 0 until bh) {
        val cy = (y.toLong() * h / bh).toInt().coerceAtMost(h - 1)
        for (x in 0 until bw) {
            val cx = (x.toLong() * w / bw).toInt().coerceAtMost(w - 1)
            val p = pixels[y * bw + x]
            val lum = 0.299 * ((p shr 16) and 0xff) +
                0.587 * ((p shr 8) and 0xff) +
                0.114 * (p and 0xff)
            val cell = cy * w + cx
            sums[cell] += lum
            counts[cell]++
        }
    }
    for (i in sums.indices) {
        if (counts[i] > 0) sums[i] /= counts[i]
    }
    return sums
}

private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}
