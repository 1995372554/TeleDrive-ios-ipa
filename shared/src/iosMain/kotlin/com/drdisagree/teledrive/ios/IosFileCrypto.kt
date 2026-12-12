package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.crypto.EncryptedStream

/**
 * File-level encryption and decryption over the same container the Android and desktop builds
 * write.
 *
 * The reason this exists at all is memory: [EncryptedStream] works on whole `ByteArray`s, which is
 * fine for a caption or a key backup but fatal for a drive that holds video. Both directions here
 * stream one frame at a time, so peak memory is a single chunk plus its sealed copy regardless of
 * how large the file is - the same bound the JVM `StreamCrypto` keeps with `java.io` streams.
 *
 * Compatibility is not re-implemented: every constant (magic, version, salt length, chunk size, the
 * nonce layout, the AAD) comes from [EncryptedStream] itself, so a file sealed here opens on
 * Android and the reverse. Only the traversal is new.
 */
internal class IosFileCrypto(private val encryptedStream: EncryptedStream) {

    /**
     * Encrypts [sourcePath] into [targetPath] and reports the plaintext bytes consumed.
     *
     * The reported figure is what the upload progress bar fills against, so it is counted here from
     * the bytes actually read rather than taken from a `stat` that could disagree with the file if
     * the user changed it mid-upload.
     *
     * A failure leaves nothing at [targetPath]: [PosixWriter] only publishes through its rename.
     */
    fun encryptFile(
        key: ByteArray,
        sourcePath: String,
        targetPath: String,
        randomBytes: (Int) -> ByteArray,
        onProgress: (plainBytesRead: Long) -> Unit = {}
    ): Long {
        val total = fileSize(sourcePath)
        require(total > 0L) { "cannot encrypt an empty or missing file: $sourcePath" }
        val salt = encryptedStream.newSalt(randomBytes)
        val writer = PosixWriter(targetPath)
        try {
            writer.write(encryptedStream.headerFor(salt))
            var offset = 0L
            var frameIndex = 0
            while (offset < total) {
                val size = minOf(EncryptedStream.CHUNK_SIZE.toLong(), total - offset).toInt()
                val plain = readRange(sourcePath, offset, size)
                    ?: error("short read at $offset of $total in $sourcePath")
                val isFinal = offset + size >= total
                writer.write(encryptedStream.sealFrame(key, salt, frameIndex, isFinal, plain))
                offset += size
                frameIndex++
                onProgress(offset)
            }
            writer.close()
            return offset
        } catch (error: Throwable) {
            writer.abandon()
            throw error
        }
    }

    /**
     * Decrypts [sourcePath] into [targetPath] and reports the plaintext bytes produced.
     *
     * Throws [IllegalArgumentException] on a bad magic, a missing salt, an implausible frame length
     * or a tag that does not verify; a caller that catches it must treat the file as unreadable
     * rather than as empty, because an empty success would look like a zero-byte download.
     */
    fun decryptFile(
        key: ByteArray,
        sourcePath: String,
        targetPath: String,
        onProgress: (plainBytesWritten: Long) -> Unit = {}
    ): Long {
        val reader = PosixReader(sourcePath)
        val writer = PosixWriter(targetPath)
        try {
            val header = reader.readExactly(encryptedStream.headerSize())
                ?: throw IllegalArgumentException("Truncated header in $sourcePath")
            val salt = encryptedStream.saltOf(header)
            var frameIndex = 0
            var written = 0L
            while (true) {
                val markerBytes = reader.readExactly(FRAME_MARKER_BYTES)
                    ?: throw IllegalArgumentException("Container ends without a final chunk")
                val marker = encryptedStream.parseFrameMarker(markerBytes)
                if (marker.sealedLength < EncryptedStream.TAG_BYTES ||
                    marker.sealedLength > EncryptedStream.CHUNK_SIZE + EncryptedStream.TAG_BYTES
                ) {
                    throw IllegalArgumentException("Invalid chunk length at frame $frameIndex")
                }
                val frame = reader.readExactly(marker.sealedLength)
                    ?: throw IllegalArgumentException("Truncated chunk at frame $frameIndex")
                val plain = encryptedStream.decryptFrame(key, salt, frameIndex, markerBytes + frame)
                writer.write(plain)
                written += plain.size
                onProgress(written)
                frameIndex++
                if (marker.isFinal) break
            }
            writer.close()
            return written
        } catch (error: Throwable) {
            writer.abandon()
            throw error
        } finally {
            reader.close()
        }
    }

    /**
     * True when [path] starts with the container magic.
     *
     * Used to decide whether a downloaded file has to be decrypted. Reading 13 bytes is cheap, and
     * asking the bytes rather than trusting the manifest means a file whose caption was lost - a
     * message edited or forwarded without its caption - still opens instead of being handed out as
     * ciphertext.
     */
    fun looksEncrypted(path: String): Boolean {
        val header = readRange(path, 0L, encryptedStream.headerSize()) ?: return false
        return runCatching { encryptedStream.saltOf(header) }.isSuccess
    }

    /** Removes a staging file, tolerating one that is already gone. */
    fun discard(path: String) {
        runCatching { removeFile(path) }
            .onFailure { SafeLog.w(TAG, "could not remove $path") }
    }

    private companion object {
        const val TAG = "IosFileCrypto"
        const val FRAME_MARKER_BYTES = 4
    }
}
