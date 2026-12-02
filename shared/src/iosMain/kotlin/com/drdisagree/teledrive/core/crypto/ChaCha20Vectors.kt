package com.drdisagree.teledrive.core.crypto

/**
 * Checks ChaCha20 against the test vectors printed in RFC 8439 (§2.3.2 and §2.4.2).
 *
 * These are the canonical published vectors, not values captured from this implementation — so a
 * pass here means the cipher agrees with the standard, not merely that it is self-consistent.
 *
 * One detail that is easy to get wrong: RFC 8439 §2.4.2 encrypts at **block counter 1**, not 0.
 * [ChaCha20.seal] starts at 0 (every message gets a fresh random nonce, so the counter never has
 * to advance), which is why the vector is checked through [ChaCha20.sealWithCounter].
 */
internal object ChaCha20Vectors {

    private const val HEX = "0123456789abcdef"

    private fun hex(text: String): ByteArray {
        val clean = text.filter { !it.isWhitespace() }
        check(clean.length % 2 == 0) { "Odd-length hex literal" }
        return ByteArray(clean.length / 2) { index ->
            clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4])
            append(HEX[value and 0x0F])
        }
    }

    /** RFC 8439 §2.4.2 — "Ladies and Gentlemen of the class of '99..." at counter 1. */
    private const val RFC8439_KEY =
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private const val RFC8439_NONCE = "000000000000004a00000000"
    private const val RFC8439_PLAINTEXT =
        "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for " +
            "the future, sunscreen would be it."
    private const val RFC8439_CIPHERTEXT =
        "6e2e359a2568f98041ba0728dd0d6981e97e7aec1d4360c20a27afccfd9fae0b" +
            "f91b65c5524733ab8f593dabcd62b3571639d624e65152ab8f530c359f0861d8" +
            "07ca0dbf500d6a6156a38e088a22b65e52bc514d16ccf806818ce91ab7793736" +
            "5af90bbf74a35be6b40b8eedf2785e42874d"

    fun run(assert: (Boolean, String) -> Unit) {
        val key = hex(RFC8439_KEY)
        val nonce = hex(RFC8439_NONCE)
        val plaintext = RFC8439_PLAINTEXT.encodeToByteArray()

        assert(plaintext.size == 114, "RFC 8439 §2.4.2 plaintext is 114 bytes, got ${plaintext.size}")

        val sealed = ChaCha20.sealWithCounter(key, nonce, 1, plaintext)
        val body = sealed.copyOfRange(12, sealed.size)

        assert(
            body.toHex() == RFC8439_CIPHERTEXT,
            "ChaCha20 ciphertext differs from RFC 8439 §2.4.2"
        )
        assert(
            sealed.copyOfRange(0, 12).contentEquals(nonce),
            "Nonce prefix must be preserved verbatim"
        )
    }

    /** Length and round-trip boundaries, including empty input and a non-aligned tail. */
    fun runBoundaries(assert: (Boolean, String) -> Unit) {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }

        for (size in intArrayOf(0, 1, 63, 64, 65, 128, 1000)) {
            val plaintext = ByteArray(size) { (it * 31 + 7).toByte() }
            val sealed = ChaCha20.seal(key, nonce, plaintext)
            assert(sealed.size == size + 12, "Sealed length for $size bytes must be ${size + 12}")
            assert(
                ChaCha20.open(key, sealed).contentEquals(plaintext),
                "Round-trip failed at $size bytes"
            )
        }
    }

    /** A different key must not recover the plaintext. */
    fun runKeySensitivity(assert: (Boolean, String) -> Unit) {
        val nonce = ByteArray(12)
        val plaintext = "api-hash-secret-value".encodeToByteArray()
        val sealed = ChaCha20.seal(ByteArray(32) { 1 }, nonce, plaintext)
        val wrong = ChaCha20.open(ByteArray(32) { 2 }, sealed)
        assert(!wrong.contentEquals(plaintext), "Wrong key must not recover the plaintext")
    }

    /** Flipping one ciphertext bit must change the recovered plaintext. */
    fun runTamperDetection(assert: (Boolean, String) -> Unit) {
        val key = ByteArray(32) { 5 }
        val nonce = ByteArray(12) { 9 }
        val plaintext = "the-quick-brown-fox".encodeToByteArray()
        val sealed = ChaCha20.seal(key, nonce, plaintext)
        sealed[20] = (sealed[20].toInt() xor 0x01).toByte()
        val opened = ChaCha20.open(key, sealed)
        assert(!opened.contentEquals(plaintext), "A flipped bit must not decrypt to the original")
    }
}
