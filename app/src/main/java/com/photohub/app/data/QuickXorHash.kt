package com.photohub.app.data

import android.util.Base64
import java.io.InputStream
import java.security.MessageDigest

/**
 * Port of Microsoft's QuickXorHash (the hash OneDrive returns for every file): a
 * 160-bit shifting XOR — each input byte is XORed in at a bit position that advances
 * by 11 bits per byte (mod 160), then the total length is XORed into the last 8 bytes.
 * Output is base64, matching the Graph API's `file.hashes.quickXorHash`.
 *
 * Verified byte-for-byte against the server's value for a real synced photo
 * (2026-07-14, 4.4 MB camera JPEG).
 */
class QuickXorHash {
    private val cells = LongArray((WIDTH_IN_BITS - 1) / 64 + 1) // 3 cells; last holds 32 bits
    private var shiftSoFar = 0
    private var lengthSoFar = 0L

    fun update(array: ByteArray, ibStart: Int, cbSize: Int) {
        var vectorArrayIndex = shiftSoFar / 64
        var vectorOffset = shiftSoFar % 64
        val iterations = minOf(cbSize, WIDTH_IN_BITS)
        for (i in 0 until iterations) {
            var isLastCell = vectorArrayIndex == cells.size - 1
            var bitsInVectorCell = if (isLastCell) WIDTH_IN_BITS % 64 else 64
            if (vectorOffset <= bitsInVectorCell - 8) {
                var j = ibStart + i
                while (j < cbSize + ibStart) {
                    cells[vectorArrayIndex] =
                        cells[vectorArrayIndex] xor ((array[j].toLong() and 0xff) shl vectorOffset)
                    j += WIDTH_IN_BITS
                }
            } else {
                val index1 = vectorArrayIndex
                val index2 = if (isLastCell) 0 else vectorArrayIndex + 1
                val low = bitsInVectorCell - vectorOffset
                var j = ibStart + i
                while (j < cbSize + ibStart) {
                    val b = array[j].toLong() and 0xff
                    cells[index1] = cells[index1] xor (b shl vectorOffset)
                    cells[index2] = cells[index2] xor (b ushr low)
                    j += WIDTH_IN_BITS
                }
            }
            vectorOffset += SHIFT
            while (vectorOffset >= bitsInVectorCell) {
                vectorArrayIndex = if (isLastCell) 0 else vectorArrayIndex + 1
                vectorOffset -= bitsInVectorCell
                isLastCell = vectorArrayIndex == cells.size - 1
                bitsInVectorCell = if (isLastCell) WIDTH_IN_BITS % 64 else 64
            }
        }
        shiftSoFar = (shiftSoFar + SHIFT * (cbSize % WIDTH_IN_BITS)) % WIDTH_IN_BITS
        lengthSoFar += cbSize
    }

    /** Finalize: little-endian cells -> 20 bytes, length XORed into the tail, base64. */
    fun digestBase64(): String {
        val rgb = ByteArray((WIDTH_IN_BITS - 1) / 8 + 1) // 20
        for (i in 0 until cells.size - 1) {
            longToLeBytes(cells[i], rgb, i * 8, 8)
        }
        longToLeBytes(cells[cells.size - 1], rgb, (cells.size - 1) * 8, rgb.size - (cells.size - 1) * 8)
        for (i in 0 until 8) {
            rgb[WIDTH_IN_BITS / 8 - 8 + i] =
                (rgb[WIDTH_IN_BITS / 8 - 8 + i].toInt() xor ((lengthSoFar ushr (8 * i)) and 0xff).toInt()).toByte()
        }
        return Base64.encodeToString(rgb, Base64.NO_WRAP)
    }

    private fun longToLeBytes(v: Long, out: ByteArray, offset: Int, count: Int) {
        for (i in 0 until count) out[offset + i] = ((v ushr (8 * i)) and 0xff).toByte()
    }

    private companion object {
        const val WIDTH_IN_BITS = 160
        const val SHIFT = 11
    }
}

/**
 * One-pass dual hash of a stream: Dropbox content_hash (hex) + OneDrive quickXorHash
 * (base64). One file read serves both clouds' identity checks.
 */
fun computeDualContentHashes(input: InputStream): Pair<String, String> {
    val overall = MessageDigest.getInstance("SHA-256")
    val block = MessageDigest.getInstance("SHA-256")
    val qxh = QuickXorHash()
    val buf = ByteArray(64 * 1024)
    var inBlock = 0
    while (true) {
        val read = input.read(buf)
        if (read < 0) break
        qxh.update(buf, 0, read)
        var off = 0
        while (off < read) {
            val take = minOf(read - off, DROPBOX_BLOCK_SIZE - inBlock)
            block.update(buf, off, take)
            off += take
            inBlock += take
            if (inBlock == DROPBOX_BLOCK_SIZE) {
                overall.update(block.digest()) // digest() also resets the block digest
                inBlock = 0
            }
        }
    }
    if (inBlock > 0) overall.update(block.digest())
    val dropboxHex = overall.digest().joinToString("") { "%02x".format(it) }
    return dropboxHex to qxh.digestBase64()
}

private const val DROPBOX_BLOCK_SIZE = 4 * 1024 * 1024
