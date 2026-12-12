package com.drdisagree.teledrive.core.crypto

/**
 * The key backup file, in a form every target can read.
 *
 * Byte-compatible with the JVM `KeyBackupCodec` on purpose: a backup written by the Android build
 * has to restore on iOS and the reverse, so the layout, the magic, the iteration count and the
 * passphrase encoding are all fixed by what the other platform already wrote. Only the two
 * dependencies differ - [PortablePassphraseKdf] instead of `SecretKeyFactory`, [EncryptedStream]
 * instead of [StreamCrypto] - and both were verified to produce the same bytes.
 *
 * Layout: `MAGIC(4) VERSION(1) iterations(4, big endian) salt(16) hintLength(2) hint(utf8)`, then
 * the sealed key blob. The hint is plaintext by design, so the UI must warn against a passphrase
 * in it.
 */
internal class PortableKeyBackupCodec(
    private val passphraseKdf: PortablePassphraseKdf,
    private val encryptedStream: EncryptedStream,
    private val randomBytes: (Int) -> ByteArray
) {

    fun encode(contentKey: ByteArray, passphrase: CharArray, hint: String?): ByteArray {
        val salt = passphraseKdf.newSalt()
        val kek = passphraseKdf.deriveKey(passphrase, salt)
        val sealed = encryptedStream.encryptBytes(kek, contentKey, randomBytes)
        val hintBytes = hint.orEmpty().take(MAX_HINT_LENGTH).encodeToByteArray()
        val out = ByteArray(
            MAGIC.size + 1 + 4 + salt.size + 2 + hintBytes.size + sealed.size
        )
        var at = 0
        MAGIC.copyInto(out, at); at += MAGIC.size
        out[at] = VERSION; at += 1
        writeInt(out, at, PortablePassphraseKdf.ITERATIONS); at += 4
        salt.copyInto(out, at); at += salt.size
        out[at] = ((hintBytes.size ushr 8) and 0xFF).toByte()
        out[at + 1] = (hintBytes.size and 0xFF).toByte()
        at += 2
        hintBytes.copyInto(out, at); at += hintBytes.size
        sealed.copyInto(out, at)
        return out
    }

    fun readInfo(blob: ByteArray): KeyBackupInfo? = runCatching {
        var at = headerStart(blob)
        val hintLength = readShort(blob, at)
        at += 2
        require(hintLength in 0..MAX_HINT_LENGTH * 4) { "Invalid hint length" }
        require(at + hintLength <= blob.size) { "Truncated hint" }
        val hint = blob.copyOfRange(at, at + hintLength).decodeToString()
        KeyBackupInfo(hint = hint.takeIf { it.isNotEmpty() })
    }.getOrNull()

    /** Null when the passphrase is wrong or the blob is corrupt. */
    fun decode(blob: ByteArray, passphrase: CharArray): ByteArray? = runCatching {
        // The fixed prefix is validated here as well as in [readInfo]: the JVM codec rejects a
        // damaged magic or version before touching the ciphertext, and diverging would mean a byte
        // this platform accepts is a byte the other one refuses.
        val hintStart = headerStart(blob)
        val iterations = readInt(blob, MAGIC.size + 1)
        require(iterations in 10_000..10_000_000) { "Implausible iteration count" }
        val saltStart = MAGIC.size + 1 + 4
        val salt = blob.copyOfRange(saltStart, saltStart + SALT_LENGTH)
        var at = hintStart
        val hintLength = readShort(blob, at)
        at += 2
        require(hintLength in 0..MAX_HINT_LENGTH * 4) { "Invalid hint length" }
        require(at + hintLength <= blob.size) { "Truncated hint" }
        at += hintLength
        val sealed = blob.copyOfRange(at, blob.size)
        val kek = passphraseKdf.deriveKey(passphrase, salt, iterations)
        encryptedStream.decryptBytes(kek, sealed)
    }.getOrNull()

    /** Validates the fixed prefix and returns the offset of the hint length. */
    private fun headerStart(blob: ByteArray): Int {
        require(blob.size >= MAGIC.size + 1 + 4 + SALT_LENGTH + 2) { "Truncated header" }
        for (i in MAGIC.indices) {
            require(blob[i] == MAGIC[i]) { "Not a key backup" }
        }
        require(blob[MAGIC.size] == VERSION) { "Unsupported version" }
        return MAGIC.size + 1 + 4 + SALT_LENGTH
    }

    private fun writeInt(target: ByteArray, at: Int, value: Int) {
        target[at] = ((value ushr 24) and 0xFF).toByte()
        target[at + 1] = ((value ushr 16) and 0xFF).toByte()
        target[at + 2] = ((value ushr 8) and 0xFF).toByte()
        target[at + 3] = (value and 0xFF).toByte()
    }

    private fun readInt(source: ByteArray, at: Int): Int =
        ((source[at].toInt() and 0xFF) shl 24) or
            ((source[at + 1].toInt() and 0xFF) shl 16) or
            ((source[at + 2].toInt() and 0xFF) shl 8) or
            (source[at + 3].toInt() and 0xFF)

    private fun readShort(source: ByteArray, at: Int): Int =
        ((source[at].toInt() and 0xFF) shl 8) or (source[at + 1].toInt() and 0xFF)

    companion object {
        private val MAGIC = byteArrayOf(0x54, 0x44, 0x4B, 0x42) // "TDKB"
        private const val VERSION: Byte = 1
        private const val SALT_LENGTH = 16
        private const val MAX_HINT_LENGTH = 128
        const val BACKUP_FILE_NAME = "teledrive.keybackup"
    }
}
