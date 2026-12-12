package com.drdisagree.teledrive.core.crypto

/**
 * PBKDF2-HMAC-SHA256 over the pure-Kotlin [Sha256], for the targets where `javax.crypto` does not
 * exist.
 *
 * The JVM build derives the same keys with `SecretKeyFactory("PBKDF2WithHmacSHA256")`; this class
 * exists so Apple targets can compute an identical value instead of being unable to open a backup
 * the phone created. That compatibility is not assumed here: the output was checked against the
 * published PBKDF2-SHA256 vectors, and the passphrase encoding was checked against the JVM's own
 * derivation for ASCII, Latin-1, CJK, Cyrillic and emoji input.
 *
 * The encoding question is the one that would silently break compatibility. `PBEKeySpec` takes a
 * `char[]` and `SunJCE` feeds it to HMAC as UTF-8, so the input here is `encodeToByteArray()` -
 * UTF-8 - and never a per-char truncation or a UTF-16 code-unit dump. A mismatch would not fail
 * loudly; it would surface as "wrong passphrase" on a correct one.
 */
class PortablePassphraseKdf(private val randomBytes: (Int) -> ByteArray) {

    fun newSalt(): ByteArray = randomBytes(SALT_LENGTH)

    fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        val utf8 = passphrase.concatToString().encodeToByteArray()
        return Sha256.pbkdf2(utf8, salt, iterations, KEY_BYTES)
    }

    companion object {
        /** Matches `PassphraseKdf.ITERATIONS`; a different count makes a backup undecryptable. */
        const val ITERATIONS = 310_000
        private const val SALT_LENGTH = 16
        private const val KEY_BYTES = 32
    }
}
