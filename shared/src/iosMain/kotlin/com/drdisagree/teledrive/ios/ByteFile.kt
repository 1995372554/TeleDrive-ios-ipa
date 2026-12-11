package com.drdisagree.teledrive.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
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
        // `fopen` hands back CPointer<__sFILE>, which is a CValuesRef, so `ftell` takes it directly.
        val size = ftell(stream)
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

/**
 * Deletes [path], tolerating one that is already gone.
 *
 * The cache drops a file for a drive the account no longer has, and the caller has no way to
 * distinguish "never written" from "removed a moment ago". Returning normally for a missing file
 * keeps that call site free of a check that would race the filesystem anyway.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun removeFile(path: String) {
    remove(path)
}

/**
 * Bytes in [path], or 0 when it is missing or unreadable.
 *
 * Separate from [readBytes] because that one refuses anything over a megabyte: reading a photo
 * into memory to learn its length would report 0 for every real image, and the upload progress bar
 * would then have no denominator to fill against. Seeking to the end costs one `stat`-sized
 * operation and never touches the file's contents.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun fileSize(path: String): Long {
    val stream = fopen(path, "rb") ?: return 0L
    try {
        if (fseek(stream, 0L, SEEK_END) != 0) return 0L
        val size = ftell(stream)
        return if (size > 0L) size else 0L
    } finally {
        fclose(stream)
    }
}
