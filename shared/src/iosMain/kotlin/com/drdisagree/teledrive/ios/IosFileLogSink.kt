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

    override fun write(level: Char, tag: String, message: String, throwable: Throwable?) {
        // One failure disables the sink: a full disk or a removed container would otherwise make
        // every log call retry an open that cannot succeed.
        if (failed) return
        val text = buildString {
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
