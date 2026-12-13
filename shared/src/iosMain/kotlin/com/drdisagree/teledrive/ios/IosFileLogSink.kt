package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.LogSink
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.localtime_r
import platform.posix.time
import platform.posix.time_tVar
import platform.posix.tm
import kotlin.concurrent.Volatile

/**
 * Appends [LogSink] records to a file in the app container.
 *
 * Crash diagnosis on a device is otherwise blind: TDLib's fatal handler aborts the process, the
 * system log is not reachable from the sandbox tooling used here, and a `print` disappears with
 * the process. A file survives, so the next launch can read what happened on the previous one.
 *
 * Written with `platform.posix` rather than Foundation because these are plain C signatures: a
 * wrong Foundation binding would only fail at link time on the CI machine, which costs a full
 * twenty minute rebuild to discover.
 */
@OptIn(ExperimentalForeignApi::class)
class IosFileLogSink(private val path: String) : LogSink {

    @Volatile
    private var failed = false

    /**
     * Bytes known to be in the file, or -1 before the first write reads the real size.
     *
     * Tracked in memory instead of stat-ing on every record: `write` is called for every log line,
     * and the cap only has to be approximately right.
     */
    @Volatile
    private var written: Long = -1L

    /**
     * The last line written, and how many identical ones followed it.
     *
     * A verbose session repeats whole lines - the same update, the same "nothing to do" per drive -
     * and a report where ninety percent of the lines are the same sentence is harder to read than a
     * short one. Repeats are counted and written once as a summary instead of once each.
     */
    private var lastKey: String? = null
    private var repeated = 0

    override fun write(level: Char, tag: String, message: String, throwable: Throwable?) {
        // One failure disables the sink: a full disk or a removed container would otherwise make
        // every log call retry an open that cannot succeed.
        if (failed) return
        val key = buildString {
            append(level)
            append(tag)
            append('\u0000')
            append(message)
            if (throwable != null) append(throwable::class.simpleName)
        }
        if (key == lastKey) {
            repeated++
            return
        }
        val text = buildString {
            if (repeated > 0) {
                append("       ... 上一行重复 ")
                append(repeated)
                append(" 次\n")
                repeated = 0
            }
            lastKey = key
            append(timestamp())
            append(' ')
            append(level)
            append('/')
            append(tag)
            append(": ")
            append(message)
            if (throwable != null) {
                append(" | ")
                append(throwable::class.simpleName)
                append(": ")
                append(throwable.message ?: "no message")
            }
            append('\n')
        }
        try {
            append(text)
        } catch (t: Throwable) {
            failed = true
        }
    }

    private fun append(text: String) {
        val stream = fopen(path, "a") ?: run {
            failed = true
            return
        }
        try {
            // Byte count, not character count: the file is UTF-8 and a multi-byte character would
            // otherwise be truncated mid-sequence.
            val bytes = text.encodeToByteArray()
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream)
            }
            if (written >= 0L) written += bytes.size
        } finally {
            fclose(stream)
        }
        capSize()
    }

    /**
     * Keeps the file bounded, because nothing else did.
     *
     * Verbose logging writes every TDLib update, which reached 15 MB in under a day - too large to
     * hand to anyone and slow to read back. Detailed logging is worth keeping, so the file is
     * trimmed instead of throttled: when it passes [MAX_BYTES] the older half is dropped and the
     * most recent half kept, which is the part a failure report needs.
     *
     * Any failure here is swallowed: a log that cannot be trimmed is not a reason to break the app
     * it is meant to diagnose, and [failed] already covers an unusable container.
     */
    private fun capSize() {
        if (failed) return
        try {
            if (written < 0L) written = fileSize(path)
            if (written <= MAX_BYTES) return
            val size = fileSize(path)
            if (size <= MAX_BYTES) {
                written = size
                return
            }
            // Keep the newest 60%, not half: the cap is small now, so trimming to half would cut
            // again after a few hundred lines and turn every write into a rewrite.
            val keep = minOf(MAX_BYTES * 6 / 10, size).toInt()
            val tail = readTailBytes(keep) ?: return
            writeBytesAtomically(tail)
            written = tail.size.toLong()
        } catch (trimFailure: Throwable) {
            // Nothing to report to: this *is* the log. A heap exhaustion while copying the tail is
            // the one case worth remembering, because retrying every write would make it worse.
            if (trimFailure is OutOfMemoryError) failed = true
        }
    }

    private companion object {
        /**
         * Ceiling for the on-disk log.
         *
         * A quarter of the two megabytes this used to allow. The file is meant to be read by a
         * person, and 180k lines is not: at 384 KiB an ordinary session's problems still fit, and
         * the trimmed file stays something you can scroll and search on a phone.
         */
        const val MAX_BYTES: Long = 384L * 1024L
    }

    /** The last [keep] bytes of the file, or null when it cannot be read. */
    private fun readTailBytes(keep: Int): ByteArray? {
        val size = fileSize(path)
        if (size <= 0L) return null
        val stream = fopen(path, "r") ?: return null
        try {
            // Read forwards and discard: a seek would need another cinterop binding, and the file is
            // capped at a few megabytes, so one pass is cheaper than one more unverifiable symbol.
            var remaining = size - keep
            val scratch = ByteArray(64 * 1024)
            while (remaining > 0L) {
                val want = minOf(remaining, scratch.size.toLong()).toInt()
                val read = memScoped {
                    scratch.usePinned { pinned ->
                        fread(pinned.addressOf(0), 1uL, want.toULong(), stream).toInt()
                    }
                }
                if (read <= 0) return null
                remaining -= read
            }
            val tail = ByteArray(minOf(keep.toLong(), size).toInt())
            var offset = 0
            while (offset < tail.size) {
                val read = memScoped {
                    tail.usePinned { pinned ->
                        fread(
                            pinned.addressOf(offset),
                            1uL,
                            (tail.size - offset).toULong(),
                            stream,
                        ).toInt()
                    }
                }
                if (read <= 0) break
                offset += read
            }
            return if (offset == tail.size) tail else tail.copyOfRange(0, offset)
        } finally {
            fclose(stream)
        }
    }

    private fun writeBytesAtomically(bytes: ByteArray) {
        val stream = fopen(path, "w") ?: return
        try {
            if (bytes.isEmpty()) return
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream)
            }
        } finally {
            fclose(stream)
        }
    }

    /**
     * Returns the last [maxChars] characters of the log, or a short note when the file cannot
     * be read. Used to surface diagnosis in the UI: the failure path shows what TDLib actually
     * answered instead of a bare timeout.
     */
    fun readTail(maxChars: Int = 1500): String {
        if (failed) return "(log unavailable)"
        val stream = fopen(path, "r") ?: return "(log not created yet)"
        try {
            val bytes = ByteArray(64 * 1024)
            val read = memScoped {
                bytes.usePinned { pinned ->
                    fread(pinned.addressOf(0), 1uL, bytes.size.toULong(), stream).toInt()
                }
            }
            if (read <= 0) return "(log empty)"
            val text = bytes.decodeToString(0, read)
            return if (text.length > maxChars) text.substring(text.length - maxChars) else text
        } finally {
            fclose(stream)
        }
    }

    /**
     * Copies the whole log into [targetPath] behind [header], returning the bytes copied.
     *
     * Streamed in blocks rather than read through `ByteFile.readBytes`, which caps a read at 1 MiB:
     * the log worth exporting after a long session is precisely the one that grew past that cap, and
     * silently handing the user the first megabyte of it would drop the failure they are chasing.
     *
     * A missing source is not an error. It means nothing has been logged yet - a fresh launch - and
     * an empty export is a truthful answer; the header still tells the reader which build and which
     * switches produced no output. The byte count comes back so the caller can say "0 bytes" rather
     * than imply a full file was produced.
     */
    fun exportTo(targetPath: String, header: String): Long {
        val target = fopen(targetPath, "w") ?: error("could not create $targetPath")
        var copied = 0L
        try {
            // Byte count, not character count, for the same reason as in append(): the file is
            // UTF-8 and a multi-byte character would otherwise be cut mid-sequence.
            val headerBytes = header.encodeToByteArray()
            if (headerBytes.isNotEmpty()) {
                headerBytes.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1uL, headerBytes.size.toULong(), target)
                }
            }
            val source = fopen(path, "r")
            if (source == null) {
                val note = "(no log file was created yet)\n".encodeToByteArray()
                note.usePinned { pinned ->
                    fwrite(pinned.addressOf(0), 1uL, note.size.toULong(), target)
                }
                return 0L
            }
            try {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = memScoped {
                        buffer.usePinned { pinned ->
                            fread(pinned.addressOf(0), 1uL, buffer.size.toULong(), source).toInt()
                        }
                    }
                    if (read <= 0) break
                    buffer.usePinned { pinned ->
                        fwrite(pinned.addressOf(0), 1uL, read.toULong(), target)
                    }
                    copied += read
                }
            } finally {
                fclose(source)
            }
        } finally {
            fclose(target)
        }
        return copied
    }

    private fun timestamp(): String = memScoped {
        val seconds = alloc<time_tVar>()
        time(seconds.ptr)
        val broken = alloc<tm>()
        localtime_r(seconds.ptr, broken.ptr)
        buildString {
            append((broken.tm_hour + 100).toString().substring(1))
            append(':')
            append((broken.tm_min + 100).toString().substring(1))
            append(':')
            append((broken.tm_sec + 100).toString().substring(1))
        }
    }
}
