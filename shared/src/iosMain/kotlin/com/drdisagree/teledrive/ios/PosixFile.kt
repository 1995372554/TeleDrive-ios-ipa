package com.drdisagree.teledrive.ios

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.FILE
import platform.posix.feof
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.fwrite
import platform.posix.remove
import platform.posix.rename
import platform.posix.SEEK_SET

/**
 * Streaming file access for the encrypted transfer path.
 *
 * [readBytes] in `ByteFile.kt` caps at one megabyte because it exists for credential-sized blobs
 * and refusing a huge file there is the correct behaviour. A drive, however, holds videos of
 * several hundred megabytes, and an encryption pass that materialises one of those as a single
 * `ByteArray` would be killed by the OS on the first real upload. These two types therefore keep
 * one `FILE*` open and move the data a chunk at a time, which is the same order of memory the
 * JVM `StreamCrypto` uses.
 *
 * Kept here rather than folded into `ByteFile.kt` so that file stays exactly the small,
 * already-tested blob helper it was: the failure mode of a leaky `FILE*` in shared code would be
 * a corrupt credential file, which is unrecoverable, while these are only ever pointed at a
 * staging copy that can be deleted and rebuilt.
 */

/**
 * Reads one chunk of [path] starting at [offset].
 *
 * Returns null when the file is shorter than requested or the read fails; the caller turns that
 * into a failed upload rather than a silently truncated ciphertext.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun readRange(path: String, offset: Long, size: Int): ByteArray? {
    if (size <= 0) return ByteArray(0)
    val stream = fopen(path, "rb") ?: return null
    try {
        if (fseek(stream, offset, SEEK_SET) != 0) return null
        val bytes = ByteArray(size)
        val read = bytes.usePinned { pinned ->
            fread(pinned.addressOf(0), 1uL, size.toULong(), stream).toInt()
        }
        if (read != size) return null
        return bytes
    } finally {
        fclose(stream)
    }
}

/**
 * Sequential reader over one open descriptor.
 *
 * Separate from [readRange] because the decrypt path walks frames whose length it only learns as
 * it goes: reopening and seeking per frame would turn one pass into two syscalls per megabyte, and
 * on a slow device that is visible in the progress bar.
 */
@OptIn(ExperimentalForeignApi::class)
internal class PosixReader(path: String) {

    private var stream: CPointer<FILE>? = fopen(path, "rb")
        ?: error("cannot open $path for reading")

    /** Exactly [size] bytes, or null at end of file or on a short read. */
    fun readExactly(size: Int): ByteArray? {
        if (size <= 0) return ByteArray(0)
        val handle = stream ?: return null
        if (feof(handle) != 0) return null
        val bytes = ByteArray(size)
        val read = bytes.usePinned { pinned ->
            fread(pinned.addressOf(0), 1uL, size.toULong(), handle).toInt()
        }
        if (read != size) return null
        return bytes
    }

    fun close() {
        val handle = stream ?: return
        stream = null
        fclose(handle)
    }
}

/**
 * Sequential writer that publishes only through [close].
 *
 * Writes go to `<path>.tmp` and the rename happens on a clean close, so a crash or a cancel halfway
 * through an encryption pass leaves no half-container at the real path. An interrupted `fwrite`
 * reports a short count rather than throwing, hence the explicit check: a partial frame would
 * otherwise be discovered only when the file is opened again, months later, with no way to say
 * which upload produced it.
 */
@OptIn(ExperimentalForeignApi::class)
internal class PosixWriter(path: String) {

    private val target = path
    private val temporary = "$path.tmp"
    private var stream: CPointer<FILE>? = fopen(temporary, "wb")
        ?: error("cannot open $temporary for writing")
    private var closed = false

    fun write(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val handle = stream ?: error("writer for $target is already closed")
        val written = bytes.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), handle)
        }
        if (written.toInt() != bytes.size) error("short write to $temporary")
    }

    /** Flushes, closes and moves the temporary file into place. */
    fun close() {
        if (closed) return
        closed = true
        val handle = stream ?: return
        stream = null
        fclose(handle)
        remove(target)
        if (rename(temporary, target) != 0) error("cannot move $temporary into place")
    }

    /** Drops the partial file. Safe after [close], and safe to call twice. */
    fun abandon() {
        val handle = stream
        if (handle != null) {
            stream = null
            fclose(handle)
        }
        closed = true
        remove(temporary)
    }
}
