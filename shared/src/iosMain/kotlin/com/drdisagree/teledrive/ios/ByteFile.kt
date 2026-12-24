package com.drdisagree.teledrive.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.Foundation.NSFileManager
import platform.posix.DT_DIR
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rewind
import platform.posix.SEEK_END
import platform.posix.access
import platform.posix.F_OK

/**
 * Whole-file byte helpers built on `platform.posix`.
 *
 * The credential store needs to read and write a small binary blob. Foundation's `NSData` would
 * mean an unverifiable Kotlin/Native binding that only fails at link time on the CI machine, and
 * the log sink already proves these C signatures work on device.
 */

private const val MAX_STORED_BYTES = 1024 * 1024

/**
 * A suffix that makes one write's temporary file its own.
 *
 * Every download used the fixed name `<path>.tmp`, and downloads run side by side on
 * [kotlinx.coroutines.Dispatchers.IO]. Two saves at the same moment therefore opened the same
 * temporary file: the first one renamed it away, the second one's `rename` then failed with
 * "cannot move … into place" - the error the download history kept logging on device while
 * records were being lost. Random names remove the sharing rather than hiding the failure.
 */
private fun writeSuffix(): String {
    val bytes = Arc4RandomSource.nextBytes(6)
    return bytes.joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}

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
 * Copies [from] to [to] through a 64 KiB buffer, so a multi-gigabyte video does not have to fit in
 * memory. Returns false on any failure and removes the half copy it wrote.
 *
 * Used to move a plain download out of TDLib's own cache into Documents: the engine's copy is
 * evicted on its schedule and its container path changes on reinstall, while a "saved to this
 * device" file has to survive both.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun copyFile(from: String, to: String): Boolean {
    val input = fopen(from, "rb") ?: return false
    try {
        val output = fopen(to, "wb") ?: return false
        try {
            val buffer = ByteArray(64 * 1024)
            buffer.usePinned { pinned ->
                while (true) {
                    val read = fread(pinned.addressOf(0), 1uL, buffer.size.toULong(), input)
                    if (read == 0uL) break
                    val written = fwrite(pinned.addressOf(0), 1uL, read, output)
                    if (written != read) {
                        remove(to)
                        return false
                    }
                }
            }
        } finally {
            fclose(output)
        }
    } finally {
        fclose(input)
    }
    return true
}

/**
 * Moves [from] to [to]: a plain rename when both sit on one filesystem, a copy plus delete when
 * they do not. Used to pull the saved copies out of Documents, which this container replaces on
 * an install, into the persistent downloads directory without doubling the bytes.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun moveFile(from: String, to: String): Boolean {
    if (rename(from, to) == 0) return true
    if (!copyFile(from, to)) return false
    removeFile(from)
    return true
}

/**
 * Writes [bytes] to [path] through a temporary file and a rename, so an interrupted write can
 * never leave a half-written credential file behind.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun writeBytes(path: String, bytes: ByteArray) {
    // addressOf(0) is undefined for an empty array, and an empty credential blob has no meaning.
    require(bytes.isNotEmpty()) { "refusing to write an empty payload to $path" }
    val temporary = "$path.${writeSuffix()}.tmp"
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
    if (rename(temporary, path) != 0) {
        // The download history hit exactly this on device: the target could not be replaced even
        // though the temp file was written in the same directory. Whatever is in the way (a
        // leftover directory, a file the C call will not overwrite), clear it with Foundation and
        // try once more; when the rename still refuses, write the destination directly so the
        // record survives instead of being lost on every save.
        NSFileManager.defaultManager.removeItemAtPath(path, null)
        if (rename(temporary, path) != 0) {
            val direct = fopen(path, "wb") ?: error("cannot move $temporary into place")
            try {
                val written = bytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), direct)
                }
                if (written.toInt() != bytes.size) error("short write to $path")
            } finally {
                fclose(direct)
            }
            remove(temporary)
        }
    }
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
 * Copies the plain files of [from] into [to], skipping anything [to] already has.
 *
 * Used once on launch to move the thumbnails an earlier build left in NSCachesDirectory into the
 * persistent directory. Subdirectories are skipped on purpose: only the flat file layout this app
 * writes is migrated, and an unknown directory is not something to copy blindly.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun copyFilesIfMissing(from: String, to: String) {
    val directory = opendir(from) ?: return
    try {
        while (true) {
            val item = readdir(directory) ?: break
            val name = item.pointed.d_name.toKString()
            if (name == "." || name == "..") continue
            if (item.pointed.d_type.toInt() == DT_DIR) continue
            val target = "$to/$name"
            if (fileExists(target)) continue
            val bytes = readBytes("$from/$name") ?: continue
            runCatching { writeBytes(target, bytes) }
        }
    } finally {
        closedir(directory)
    }
}

/** Names directly inside [directory], without "." and ".."; empty when it cannot be opened. */
@OptIn(ExperimentalForeignApi::class)
internal fun listFileNames(directory: String): List<String> {
    val handle = opendir(directory) ?: return emptyList()
    try {
        val names = mutableListOf<String>()
        while (true) {
            val item = readdir(handle) ?: break
            val name = item.pointed.d_name.toKString()
            if (name == "." || name == "..") continue
            names += name
        }
        return names
    } finally {
        closedir(handle)
    }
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

/**
 * True when [path] names something this process can open.
 *
 * `access(path, F_OK)` asks the same question a later `fopen` would, without creating anything.
 * Used to tell "the key was never written" from "the key exists but will not unwrap"; those two
 * states recover differently.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun fileExists(path: String): Boolean = access(path, F_OK) == 0

/**
 * Creates [path] and any missing parents, tolerating one that already exists.
 *
 * iOS reports a write into a missing container subdirectory as a failure rather than creating it,
 * so the key store cannot rely on `fopen` to make its own directory.
 *
 * Foundation rather than `mkdir`: Darwin declares `mode_t` as `unsigned short`, so the POSIX call
 * takes a `UShort` where every other platform takes a `UInt`, and a literal written for one is a
 * type error on the other. `NSFileManager` also creates the intermediate directories itself, which
 * is the behaviour needed here anyway - `staging/` under `datastore/` is created on the first
 * encrypted upload, after the launch-time directory pass has already run.
 *
 * The result is deliberately ignored: "already exists" is reported the same way as a real failure,
 * and the write that follows is what surfaces an unwritable path.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun makeDirectory(path: String) {
    if (path.isEmpty() || fileExists(path)) return
    NSFileManager.defaultManager.createDirectoryAtPath(
        path,
        true,
        null,
        null,
    )
}

/**
 * Moves [path] to a free `"<path>.unreadable[-n]"` name and reports whether it moved.
 *
 * This replaces deleting the session database when TDLib says it was written under a key this
 * install no longer has. Such a database cannot be opened here, but it is also the only record of an
 * authorized account: deleting it - which is what the rebuild path used to do - turned a fixable key
 * mismatch into "sign in again, and everything Telegram knew about this device is gone". A rename is
 * atomic, keeps the bytes, and costs nothing when they are never needed.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun movePathAside(path: String): Boolean {
    if (!fileExists(path)) return false
    var attempt = 1
    while (true) {
        val suffix = if (attempt == 1) "unreadable" else "unreadable-$attempt"
        val target = "$path.$suffix"
        if (!fileExists(target)) return rename(path, target) == 0
        attempt += 1
        if (attempt > 1000) return false
    }
}
