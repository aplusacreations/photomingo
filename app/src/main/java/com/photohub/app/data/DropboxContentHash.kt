package com.photohub.app.data

import java.io.InputStream
import java.security.MessageDigest

/**
 * Dropbox's content_hash algorithm (https://www.dropbox.com/developers/reference/content-hash):
 * split the file into 4 MiB blocks, SHA-256 each block, concatenate the block digests,
 * SHA-256 that concatenation, hex-encode. Dropbox returns this for every file in
 * list_folder, so hashing local files with the same algorithm gives exact-byte identity
 * across the two sources without uploading anything.
 */
fun computeDropboxContentHash(input: InputStream): String {
    val overall = MessageDigest.getInstance("SHA-256")
    val block = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    var inBlock = 0
    while (true) {
        val read = input.read(buf)
        if (read < 0) break
        var off = 0
        while (off < read) {
            val take = minOf(read - off, BLOCK_SIZE - inBlock)
            block.update(buf, off, take)
            off += take
            inBlock += take
            if (inBlock == BLOCK_SIZE) {
                overall.update(block.digest()) // digest() also resets the block digest
                inBlock = 0
            }
        }
    }
    if (inBlock > 0) overall.update(block.digest())
    return overall.digest().joinToString("") { "%02x".format(it) }
}

private const val BLOCK_SIZE = 4 * 1024 * 1024
