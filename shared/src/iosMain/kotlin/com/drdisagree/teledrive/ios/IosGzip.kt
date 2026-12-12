package com.drdisagree.teledrive.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.zlib.gzclose
import platform.zlib.gzopen
import platform.zlib.gzread
import platform.zlib.gzwrite

/**
 * Gzip, for the drive index only.
 *
 * The index snapshot is the one file the other builds expect to be gzipped: the JVM writes it with
 * `java.util.zip.GZIPOutputStream` and reads it with `GZIPInputStream`, and the file name says
 * `.json.gz`. Writing anything else would leave the index invisible to the Android build, so this
 * is real gzip rather than a private encoding.
 *
 * zlib ships with iOS and `platform.zlib` binds it. The plain `deflate`/`inflate` entry points are
 * macros in `zlib.h` - they expand to `deflateInit2_` with a `ZLIB_VERSION` argument and a
 * `sizeof(z_stream)` that cinterop has no C preprocessor to compute - so those macros produce no
 * Kotlin declarations at all. The `gz*` family is declared as ordinary functions and needs none of
 * that, which makes it the only zlib surface this file can rely on.
 *
 * Whole files rather than in-memory buffers, because that is the shape of both `gzopen` and the
 * caller: the index is written to a staging file and uploaded, and read back after a download.
 * It also sidesteps the one-megabyte cap the small-file reader imposes, which a drive of a few
 * thousand entries would exceed once inflated.
 *
 * Paths are passed as plain Kotlin `String`s, the same way `ByteFile.kt` passes them to `fopen`: in
 * these platform bindings a `const char *` parameter is a `String?`, not a pointer.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosGzip {

    /** One read pass; the payload is however many of these it takes. */
    private const val CHUNK = 64 * 1024

    /**
     * Deflates [bytes] into a gzip file at [path].
     *
     * Returns false rather than throwing: the only caller treats a failed index write as "no
     * index this time", which is already a supported state. Closing the stream is what writes the
     * gzip trailer, so its result counts as part of the write - a file missing its CRC is a file
     * no reader will accept.
     */
    fun writeTo(path: String, bytes: ByteArray): Boolean {
        val file = gzopen(path, "wb") ?: return false
        var ok = true
        try {
            if (bytes.isNotEmpty()) {
                val written = bytes.usePinned { input ->
                    gzwrite(file, input.addressOf(0), bytes.size.convert())
                }
                // gzwrite returns the number of uncompressed bytes it took. A short count is a
                // full disk or a bad path, and the upload would then publish a truncated index.
                ok = written == bytes.size
            }
        } finally {
            // Closing is what writes the trailer; a gzip file without its CRC is one that no
            // reader will accept, so a failed close is a failed write.
            if (gzclose(file) != 0) ok = false
        }
        return ok
    }

    /**
     * Inflates the gzip file at [path], or returns null when it is not one.
     *
     * Null rather than an exception because the only caller reads it as "no index": a channel
     * whose index was written by a future version must not break the file list. zlib detects gzip
     * and zlib wrappers alike, so an index from a build that changed container still passes.
     */
    fun readFrom(path: String): ByteArray? {
        val file = gzopen(path, "rb") ?: return null
        val chunks = ArrayList<ByteArray>()
        var total = 0
        var failed = false
        try {
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = buffer.usePinned { output ->
                    gzread(file, output.addressOf(0), CHUNK.convert())
                }
                // Negative is a corrupt stream: a truncated file reports -1 rather than a short
                // read, and half an index decodes into rows pointing at messages that may be gone.
                if (read < 0) {
                    failed = true
                    break
                }
                if (read == 0) break
                chunks += buffer.copyOf(read)
                total += read
            }
        } finally {
            gzclose(file)
        }
        if (failed) return null
        return join(chunks, total)
    }

    private fun join(chunks: List<ByteArray>, total: Int): ByteArray {
        if (chunks.size == 1) return chunks[0]
        val joined = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(joined, offset)
            offset += chunk.size
        }
        return joined
    }
}
