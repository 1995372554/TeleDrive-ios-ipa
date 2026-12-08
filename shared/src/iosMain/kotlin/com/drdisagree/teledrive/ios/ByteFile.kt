package com.drdisagree.teledrive.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.fwrite
import platform.posix.remove
import platform.posix.rename
import platform.posix.rewind
import platform.posix.SEEK_END

/**
 * Whole-file byte helpers built on `platform.posix`.
 *
 * The credential store needs to read and write a small binary blob. Foundation's `NSData` would
 * mean an unverifiable Kotlin/Native binding that only fails at link time on the CI machine, and
 * the log sink already proves these C signatures work on device.
 */

private const val MAX_STORED_BYTES = 1024 * 1024

/** Reads [path], or returns null when it does not exist or cannot be read. */
@OptIn(ExperimentalForeignApi::class)
internal fun readBytes(path: String): ByteArray? {
    val stream = fopen(path, "rb") ?: return null
    try {
        if (fseek(stream, 0L, SEEK_END) != 0) return null
        val size = ftellSize(stream)
        if (size <= 0L || size > MAX_STORED_BYTES) return null
        rewind(stream)
        val bytes = ByteArray(size.toInt())
        val read = bytes.usePinned { pinned ->
            fread(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream).toInt()
        }
        if (read != bytes.size) return null
        return bytes
    } finally {
        fclose(stream)
    }
}

/**
 * Writes [bytes] to [path] through a temporary file and a rename, so an interrupted write can
 * never leave a half-written credential file behind.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun writeBytes(path: String, bytes: ByteArray) {
    // addressOf(0) is undefined for an empty array, and an empty credential blob has no meaning.
    require(bytes.isNotEmpty()) { "refusing to write an empty payload to $path" }
    val temporary = "$path.tmp"
    val stream = fopen(temporary, "wb") ?: error("cannot open $temporary for writing")
    try {
        val written = bytes.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream)
        }
        if (written.toInt() != bytes.size) error("short write to $temporary")
    } finally {
        fclose(stream)
    }
    remove(path)
    if (rename(temporary, path) != 0) error("cannot move $temporary into place")
}

/** `ftell` behind a name that does not shadow anything in scope. */
@OptIn(ExperimentalForeignApi::class)
private fun ftellSize(stream: platform.posix.FILE): Long = platform.posix.ftell(stream)
