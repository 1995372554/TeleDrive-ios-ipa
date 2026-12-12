package com.drdisagree.teledrive.core.crypto

/**
 * AES-GCM (NIST SP 800-38D) in plain Kotlin.
 *
 * This exists because the app has to read and write the same encrypted container as the Android and
 * desktop builds, and those use `javax.crypto.Cipher("AES/GCM/NoPadding")`. iOS has no such thing:
 * Kotlin/Native exposes no cipher API, and binding CommonCrypto would put a `platform.*` symbol in
 * the build that cannot be compiled or tested off a Mac.
 *
 * A cipher is the one component that has to be *provably* correct rather than probably correct, so
 * the trade here is the opposite of what it is elsewhere: instead of one small dependency it is a
 * few hundred lines of the standard, and the tests in `AesGcmVectors.kt` pin it against the NIST
 * vectors and against the JVM implementation itself.
 *
 * Not constant time. That is a real limitation and it is acceptable only because the keys here are
 * 256-bit random values, never passphrases: a timing attack on AES needs an attacker who can submit
 * chosen ciphertexts against a key derived from a guessable secret, and PBKDF2 runs before any such
 * key is used.
 */
internal object AesGcm {

    const val BLOCK_BYTES = 16
    const val TAG_BYTES = 16

    /**
     * Encrypts [plaintext] and returns `ciphertext || tag`, the same shape as the JVM's
     * `Cipher.doFinal` under GCM.
     *
     * [nonce] must be 12 bytes and must never repeat under the same key; at 96 bits this is also
     * the length the standard optimises the counter derivation for.
     */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = EMPTY): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "AES key must be 16, 24 or 32 bytes" }
        require(nonce.size == NONCE_BYTES) { "GCM nonce must be 12 bytes" }
        val roundKeys = AesKeySchedule.expand(key)
        val h = AesKeySchedule.encryptBlock(roundKeys, ByteArray(BLOCK_BYTES))
        val j0 = deriveJ0(nonce)

        val out = ByteArray(plaintext.size + TAG_BYTES)
        val counter = j0.copyOf()
        val stream = ByteArray(BLOCK_BYTES)
        var offset = 0
        while (offset < plaintext.size) {
            increment32(counter)
            AesKeySchedule.encryptBlock(roundKeys, counter, stream)
            val take = minOf(BLOCK_BYTES, plaintext.size - offset)
            for (i in 0 until take) {
                out[offset + i] = (plaintext[offset + i].toInt() xor stream[i].toInt()).toByte()
            }
            offset += take
        }

        val tag = computeTag(roundKeys, h, j0, out, plaintext.size, aad)
        tag.copyInto(out, plaintext.size)
        return out
    }

    /**
     * Verifies and decrypts `ciphertext || tag`. Throws [IllegalArgumentException] when the tag does
     * not match, which is the same failure the JVM raises as `AEADBadTagException`.
     */
    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray = EMPTY): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "AES key must be 16, 24 or 32 bytes" }
        require(nonce.size == NONCE_BYTES) { "GCM nonce must be 12 bytes" }
        require(sealed.size >= TAG_BYTES) { "Sealed data is shorter than the tag" }
        val cipherLength = sealed.size - TAG_BYTES

        val roundKeys = AesKeySchedule.expand(key)
        val h = AesKeySchedule.encryptBlock(roundKeys, ByteArray(BLOCK_BYTES))
        val j0 = deriveJ0(nonce)

        val expected = computeTag(roundKeys, h, j0, sealed, cipherLength, aad)
        var diff = 0
        for (i in 0 until TAG_BYTES) {
            diff = diff or (expected[i].toInt() xor sealed[cipherLength + i].toInt())
        }
        if (diff != 0) throw IllegalArgumentException("Authentication tag mismatch")

        val out = ByteArray(cipherLength)
        val counter = j0.copyOf()
        val stream = ByteArray(BLOCK_BYTES)
        var offset = 0
        while (offset < cipherLength) {
            increment32(counter)
            AesKeySchedule.encryptBlock(roundKeys, counter, stream)
            val take = minOf(BLOCK_BYTES, cipherLength - offset)
            for (i in 0 until take) {
                out[offset + i] = (sealed[offset + i].toInt() xor stream[i].toInt()).toByte()
            }
            offset += take
        }
        return out
    }

    /** `J0 = nonce || 0x00000001` for a 96-bit nonce, which is the only length this app uses. */
    private fun deriveJ0(nonce: ByteArray): ByteArray {
        val j0 = ByteArray(BLOCK_BYTES)
        nonce.copyInto(j0, 0, 0, NONCE_BYTES)
        j0[BLOCK_BYTES - 1] = 1
        return j0
    }

    /** Increments the low 32 bits of the counter block, which is what GCM/96-bit does. */
    private fun increment32(block: ByteArray) {
        for (i in BLOCK_BYTES - 1 downTo BLOCK_BYTES - 4) {
            block[i] = (block[i] + 1).toByte()
            if (block[i] != 0.toByte()) return
        }
    }

    /**
     * GHASH over AAD and ciphertext, then the final `tag = GHASH XOR E(K, J0)`.
     *
     * Both inputs are zero-padded to whole blocks and their bit lengths are appended as a
     * 16-byte big-endian pair, which is the SP 800-38D section 7.1 step 5-6 shape.
     */
    private fun computeTag(
        roundKeys: ByteArray,
        h: ByteArray,
        j0: ByteArray,
        ciphertext: ByteArray,
        cipherLength: Int,
        aad: ByteArray
    ): ByteArray {
        val ghashInput = ByteArray(paddedSize(aad.size) + paddedSize(cipherLength) + 16)
        aad.copyInto(ghashInput, 0)
        ciphertext.copyInto(ghashInput, paddedSize(aad.size), 0, cipherLength)
        val lengthOffset = ghashInput.size - 16
        writeBitLength(ghashInput, lengthOffset, aad.size.toLong() * 8)
        writeBitLength(ghashInput, lengthOffset + 8, cipherLength.toLong() * 8)

        val s = ghash(h, ghashInput)
        val mask = AesKeySchedule.encryptBlock(roundKeys, j0)
        val tag = ByteArray(TAG_BYTES)
        for (i in 0 until TAG_BYTES) {
            tag[i] = (s[i].toInt() xor mask[i].toInt()).toByte()
        }
        return tag
    }

    private fun paddedSize(length: Int): Int {
        val remainder = length % BLOCK_BYTES
        return if (remainder == 0) length else length + (BLOCK_BYTES - remainder)
    }

    private fun writeBitLength(target: ByteArray, offset: Int, bitLength: Long) {
        var value = bitLength
        for (i in 7 downTo 0) {
            target[offset + i] = (value and 0xFF).toByte()
            value = value ushr 8
        }
    }

    /**
     * `Y_i = (Y_{i-1} XOR X_i) • H` in GF(2^128) under the GCM bit ordering.
     *
     * The multiplication is written most-significant-bit first, because that is how the standard
     * defines it: the reduction polynomial is applied when the shifted-out bit was 1.
     */
    private fun ghash(h: ByteArray, data: ByteArray): ByteArray {
        val y = ByteArray(BLOCK_BYTES)
        val block = ByteArray(BLOCK_BYTES)
        var offset = 0
        while (offset < data.size) {
            for (i in 0 until BLOCK_BYTES) {
                block[i] = (y[i].toInt() xor data[offset + i].toInt()).toByte()
            }
            multiply(block, h, y)
            offset += BLOCK_BYTES
        }
        return y
    }

    private fun multiply(x: ByteArray, h: ByteArray, out: ByteArray) {
        // z accumulates the product; v walks H left-shifted by one each round.
        val z = ByteArray(BLOCK_BYTES)
        val v = h.copyOf()
        for (i in 0 until 128) {
            val bit = (x[i ushr 3].toInt() ushr (7 - (i and 7))) and 1
            if (bit == 1) {
                for (j in 0 until BLOCK_BYTES) {
                    z[j] = (z[j].toInt() xor v[j].toInt()).toByte()
                }
            }
            val lsb = v[BLOCK_BYTES - 1].toInt() and 1
            shiftRightOne(v)
            if (lsb == 1) {
                // R = 11100001 || 0^120, applied to the high byte only.
                v[0] = (v[0].toInt() xor 0xE1).toByte()
            }
        }
        z.copyInto(out)
    }

    private fun shiftRightOne(block: ByteArray) {
        var carry = 0
        for (i in 0 until BLOCK_BYTES) {
            val current = block[i].toInt() and 0xFF
            block[i] = ((current ushr 1) or (carry shl 7)).toByte()
            carry = current and 1
        }
    }

    private val EMPTY = ByteArray(0)
    private const val NONCE_BYTES = 12
}
