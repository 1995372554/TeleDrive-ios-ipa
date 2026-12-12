package com.drdisagree.teledrive.core.crypto

/**
 * The encrypted-file container: `MAGIC(4) VERSION(1) SALT(8)` then, per chunk,
 * `length(4) || sealed bytes`, with the chunk index and the last-chunk flag bound as AAD so chunks
 * cannot be reordered or dropped.
 *
 * A Kotlin-only port of the container the Android and desktop builds write through
 * `javax.crypto.Cipher("AES/GCM/NoPadding")`. The byte layout is not negotiable — a file encrypted on
 * Android has to open here and the other way round — so every constant below (magic bytes, version,
 * tag size, chunk size, the shape of the per-chunk nonce and AAD) is copied from that implementation
 * rather than chosen.
 *
 * Named apart from `StreamCrypto`, which stays in `jvmCommonMain` on the `java.io` stream API. The
 * two are deliberately separate: this one works on whole `ByteArray`s because Apple's transfer paths
 * already materialise a chunk to seal it, and keeping the JVM class untouched means the platforms
 * that already ship encrypted files keep the exact code they were tested with.
 */
internal class EncryptedStream {

    /** 8 random bytes per file; the chunk nonce is `salt || chunkIndex`. */
    fun newSalt(randomBytes: (Int) -> ByteArray): ByteArray {
        val salt = randomBytes(SALT_LENGTH)
        require(salt.size == SALT_LENGTH) {
            "salt source returned ${salt.size} bytes, expected $SALT_LENGTH"
        }
        return salt
    }

    /**
     * Seals [plaintext] into a complete container.
     *
     * [salt] must be fresh per file: it is half the nonce, so reusing it across two files under one
     * key would repeat a nonce and leak the XOR of their plaintexts.
     */
    fun encryptStream(key: ByteArray, salt: ByteArray, plaintext: ByteArray): ByteArray {
        require(salt.size == SALT_LENGTH) { "salt must be $SALT_LENGTH bytes" }
        val chunks = if (plaintext.isEmpty()) 1 else (plaintext.size + CHUNK_SIZE - 1) / CHUNK_SIZE

        val header = ByteArray(headerSize())
        MAGIC.copyInto(header, 0)
        header[MAGIC.size] = VERSION.toByte()
        salt.copyInto(header, MAGIC.size + 1)

        // Seal every chunk once, then lay the container out. Sealing during the layout loop would
        // mean either allocating the output twice or sealing twice; the frame list is small because
        // a chunk is a megabyte.
        val frames = ArrayList<ByteArray>(chunks)
        var total = header.size
        for (index in 0 until chunks) {
            val offset = index * CHUNK_SIZE
            val size = minOf(CHUNK_SIZE, maxOf(0, plaintext.size - offset))
            val isFinal = index == chunks - 1
            val sealed = AesGcm.seal(
                key,
                nonceFor(salt, index),
                plaintext.copyOfRange(offset, offset + size),
                aadFor(index, isFinal)
            )
            val length = if (isFinal) sealed.size or FINAL_FLAG else sealed.size
            frames += byteArrayOf(
                (length ushr 24).toByte(),
                (length ushr 16).toByte(),
                (length ushr 8).toByte(),
                length.toByte()
            ) + sealed
            total += LENGTH_BYTES + sealed.size
        }

        val out = ByteArray(total)
        header.copyInto(out, 0)
        var cursor = header.size
        for (frame in frames) {
            frame.copyInto(out, cursor)
            cursor += frame.size
        }
        check(cursor == out.size) { "container length drifted: wrote $cursor of ${out.size}" }
        return out
    }

    /**
     * Opens a complete container. Throws [IllegalArgumentException] on a bad magic, version, tag,
     * chunk length, or trailing bytes.
     */
    fun decryptStream(key: ByteArray, blob: ByteArray): ByteArray {
        if (blob.size < headerSize()) throw IllegalArgumentException("Truncated header")
        for (i in MAGIC.indices) {
            if (blob[i] != MAGIC[i]) throw IllegalArgumentException("Not an encrypted file")
        }
        if (blob[MAGIC.size] != VERSION.toByte()) {
            throw IllegalArgumentException("Unsupported encryption version")
        }
        val salt = blob.copyOfRange(MAGIC.size + 1, headerSize())

        val parts = ArrayList<ByteArray>()
        var offset = headerSize()
        var chunkIndex = 0
        var sawFinal = false
        var total = 0
        while (!sawFinal) {
            if (offset + LENGTH_BYTES > blob.size) {
                throw IllegalArgumentException("Truncated chunk length")
            }
            val marker = intAt(blob, offset)
            offset += LENGTH_BYTES
            val isFinal = marker and FINAL_FLAG != 0
            val sealedLength = marker and FINAL_FLAG.inv()
            if (sealedLength < TAG_BYTES || sealedLength > CHUNK_SIZE + TAG_BYTES) {
                throw IllegalArgumentException("Invalid chunk length")
            }
            if (offset + sealedLength > blob.size) throw IllegalArgumentException("Truncated chunk")
            val plain = AesGcm.open(
                key,
                nonceFor(salt, chunkIndex),
                blob.copyOfRange(offset, offset + sealedLength),
                aadFor(chunkIndex, isFinal)
            )
            offset += sealedLength
            parts += plain
            total += plain.size
            sawFinal = isFinal
            chunkIndex++
        }
        if (offset != blob.size) throw IllegalArgumentException("Data after the final chunk")

        val out = ByteArray(total)
        var at = 0
        for (part in parts) {
            part.copyInto(out, at)
            at += part.size
        }
        return out
    }

    /**
     * Fixed-size frames let a seek locate the sealed bytes for any plaintext offset by arithmetic,
     * which is what makes a ranged download possible without decrypting from the start.
     */
    fun headerSize(): Int = MAGIC.size + 1 + SALT_LENGTH

    fun frameIndexOf(plainOffset: Long): Int = (plainOffset / CHUNK_SIZE).toInt()

    fun frameStart(frameIndex: Int): Long =
        headerSize() + frameIndex.toLong() * (LENGTH_BYTES + CHUNK_SIZE + TAG_BYTES)

    fun frameStoredSize(plainLength: Int): Int = LENGTH_BYTES + plainLength + TAG_BYTES

    fun storedSize(plainSize: Long): Long {
        if (plainSize <= 0) return headerSize().toLong() + frameStoredSize(0)
        val whole = plainSize / CHUNK_SIZE
        val remainder = (plainSize % CHUNK_SIZE).toInt()
        var total = headerSize().toLong() + whole * frameStoredSize(CHUNK_SIZE)
        if (remainder > 0) total += frameStoredSize(remainder)
        return total
    }

    fun saltOf(header: ByteArray): ByteArray {
        require(header.size >= headerSize()) { "Header too short" }
        for (i in MAGIC.indices) {
            if (header[i] != MAGIC[i]) throw IllegalArgumentException("Not an encrypted file")
        }
        if (header[MAGIC.size] != VERSION.toByte()) {
            throw IllegalArgumentException("Unsupported encryption version")
        }
        return header.copyOfRange(MAGIC.size + 1, headerSize())
    }

    /** Decrypts one frame in isolation, for a ranged download. */
    fun decryptFrame(key: ByteArray, salt: ByteArray, frameIndex: Int, frame: ByteArray): ByteArray {
        require(frame.size > LENGTH_BYTES) { "Frame too short" }
        val marker = intAt(frame, 0)
        val isFinal = marker and FINAL_FLAG != 0
        val sealedLength = marker and FINAL_FLAG.inv()
        if (sealedLength < TAG_BYTES || sealedLength > CHUNK_SIZE + TAG_BYTES) {
            throw IllegalArgumentException("Invalid frame length")
        }
        if (frame.size < LENGTH_BYTES + sealedLength) throw IllegalArgumentException("Truncated frame")
        return AesGcm.open(
            key,
            nonceFor(salt, frameIndex),
            frame.copyOfRange(LENGTH_BYTES, LENGTH_BYTES + sealedLength),
            aadFor(frameIndex, isFinal)
        )
    }

    /**
     * A one-shot blob sealed under its own fresh nonce: `nonce[12] || ciphertext || tag`.
     *
     * The shape used for the key backup and for an encrypted manifest caption, which are single
     * values rather than chunked streams.
     */
    fun encryptBytes(key: ByteArray, plaintext: ByteArray, randomBytes: (Int) -> ByteArray): ByteArray {
        val nonce = randomBytes(NONCE_LENGTH)
        require(nonce.size == NONCE_LENGTH) {
            "nonce source returned ${nonce.size} bytes, expected $NONCE_LENGTH"
        }
        return nonce + AesGcm.seal(key, nonce, plaintext)
    }

    fun decryptBytes(key: ByteArray, blob: ByteArray): ByteArray {
        require(blob.size > NONCE_LENGTH + TAG_BYTES) { "Blob too short" }
        val nonce = blob.copyOfRange(0, NONCE_LENGTH)
        return AesGcm.open(key, nonce, blob.copyOfRange(NONCE_LENGTH, blob.size))
    }

    /**
     * The 13-byte container header for [salt], so a streaming writer can emit it before any chunk
     * exists.
     *
     * Needed because the whole-container API above requires the entire plaintext up front, and an
     * iOS upload of a 300 MB video cannot be staged in memory. Emitting the header separately is
     * byte-identical to what [encryptStream] writes first.
     */
    fun headerFor(salt: ByteArray): ByteArray {
        require(salt.size == SALT_LENGTH) { "salt must be $SALT_LENGTH bytes" }
        val header = ByteArray(headerSize())
        MAGIC.copyInto(header, 0)
        header[MAGIC.size] = VERSION.toByte()
        salt.copyInto(header, MAGIC.size + 1)
        return header
    }

    /**
     * Seals one frame in isolation: `length(4) || sealed`, the exact bytes [encryptStream] would
     * place at that position.
     *
     * [isFinal] must be true for the last frame only; it is bound as AAD, so a caller that marks
     * the wrong frame final produces a container that will not open - which is the point, since the
     * alternative is a silently truncated file.
     */
    fun sealFrame(
        key: ByteArray,
        salt: ByteArray,
        frameIndex: Int,
        isFinal: Boolean,
        plain: ByteArray
    ): ByteArray {
        require(salt.size == SALT_LENGTH) { "salt must be $SALT_LENGTH bytes" }
        require(plain.size <= CHUNK_SIZE) { "chunk exceeds $CHUNK_SIZE bytes" }
        val sealed = AesGcm.seal(key, nonceFor(salt, frameIndex), plain, aadFor(frameIndex, isFinal))
        val length = if (isFinal) sealed.size or FINAL_FLAG else sealed.size
        return byteArrayOf(
            (length ushr 24).toByte(),
            (length ushr 16).toByte(),
            (length ushr 8).toByte(),
            length.toByte()
        ) + sealed
    }

    /**
     * Splits a 4-byte frame marker into its sealed length and its final-chunk flag.
     *
     * Public only so a streaming reader does not have to reimplement the flag arithmetic that
     * [decryptStream] performs inline.
     */
    fun parseFrameMarker(marker: ByteArray): FrameMarker {
        require(marker.size >= LENGTH_BYTES) { "marker must be $LENGTH_BYTES bytes" }
        val value = intAt(marker, 0)
        return FrameMarker(
            sealedLength = value and FINAL_FLAG.inv(),
            isFinal = value and FINAL_FLAG != 0
        )
    }

    /** One decoded frame marker; see [parseFrameMarker]. */
    data class FrameMarker(val sealedLength: Int, val isFinal: Boolean)

    private fun nonceFor(salt: ByteArray, chunkIndex: Int): ByteArray {
        val nonce = ByteArray(NONCE_LENGTH)
        salt.copyInto(nonce, 0, 0, SALT_LENGTH)
        nonce[SALT_LENGTH] = (chunkIndex ushr 24).toByte()
        nonce[SALT_LENGTH + 1] = (chunkIndex ushr 16).toByte()
        nonce[SALT_LENGTH + 2] = (chunkIndex ushr 8).toByte()
        nonce[SALT_LENGTH + 3] = chunkIndex.toByte()
        return nonce
    }

    private fun aadFor(chunkIndex: Int, isFinal: Boolean): ByteArray = byteArrayOf(
        (VERSION ushr 24).toByte(),
        (VERSION ushr 16).toByte(),
        (VERSION ushr 8).toByte(),
        VERSION.toByte(),
        (chunkIndex ushr 24).toByte(),
        (chunkIndex ushr 16).toByte(),
        (chunkIndex ushr 8).toByte(),
        chunkIndex.toByte(),
        if (isFinal) 1 else 0
    )

    private fun intAt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    internal companion object {
        /** "TDE1" — a container that does not start with this is not ours. */
        private val MAGIC = byteArrayOf(0x54, 0x44, 0x45, 0x31)
        private const val VERSION = 1
        private const val FINAL_FLAG = 1 shl 31
        const val CHUNK_SIZE = 1024 * 1024
        const val TAG_BYTES = 16
        private const val LENGTH_BYTES = 4
        private const val SALT_LENGTH = 8
        private const val NONCE_LENGTH = 12
    }
}
