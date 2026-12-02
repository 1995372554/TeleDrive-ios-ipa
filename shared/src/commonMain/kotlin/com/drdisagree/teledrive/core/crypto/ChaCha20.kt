package com.drdisagree.teledrive.core.crypto

/**
 * ChaCha20 (RFC 8439) in pure Kotlin.
 *
 * Written out rather than bound to a platform crypto framework for one reason: this code runs on
 * iOS, where every `platform.*` binding is unverifiable from the build machine, and a cipher is
 * exactly the kind of code that must be provably correct rather than probably correct. Being pure
 * Kotlin means the same implementation is exercised by the unit tests on every host.
 *
 * Wire format of a sealed value: `nonce[12] || ciphertext`. The per-message nonce comes from a
 * caller-supplied random source, so the owner of the key never has to think about reuse.
 */
internal object ChaCha20 {

    /** Internal rather than private: [KeyDerivation] sizes its labels and keys from these. */
    internal const val KEY_BYTES = 32
    internal const val NONCE_BYTES = 12
    internal const val BLOCK_BYTES = 64

    /** 12-byte nonce followed by a ChaCha20 keystream XOR against [plaintext]. */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray): ByteArray =
        sealWithCounter(key, nonce, 0, plaintext)

    /**
     * Same as [seal] but with an explicit initial block counter.
     *
     * [seal] starts at zero because a fresh random nonce is drawn for every message, so the
     * counter never has to advance between messages. The explicit form exists so the RFC test
     * vectors — which are defined at counter 1 — can be checked byte for byte.
     */
    internal fun sealWithCounter(
        key: ByteArray,
        nonce: ByteArray,
        counter: Int,
        plaintext: ByteArray
    ): ByteArray {
        require(key.size == KEY_BYTES) { "ChaCha20 needs a 32-byte key, got ${key.size}" }
        require(nonce.size == NONCE_BYTES) { "ChaCha20 needs a 12-byte nonce, got ${nonce.size}" }
        val output = ByteArray(NONCE_BYTES + plaintext.size)
        nonce.copyInto(output, 0)
        applyKeystream(key, nonce, counter, plaintext, output, NONCE_BYTES)
        return output
    }

    /** Inverse of [seal]; throws when the ciphertext is too short to carry a nonce. */
    fun open(key: ByteArray, sealed: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "ChaCha20 needs a 32-byte key, got ${key.size}" }
        require(sealed.size >= NONCE_BYTES) { "Sealed value is too short to hold a nonce" }
        val nonce = sealed.copyOfRange(0, NONCE_BYTES)
        val body = sealed.copyOfRange(NONCE_BYTES, sealed.size)
        val output = ByteArray(body.size)
        applyKeystream(key, nonce, 0, body, output, 0)
        return output
    }

    private fun applyKeystream(
        key: ByteArray,
        nonce: ByteArray,
        initialCounter: Int,
        input: ByteArray,
        output: ByteArray,
        outputOffset: Int
    ) {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        for (i in 0 until 8) {
            state[4 + i] = littleEndianInt(key, i * 4)
        }
        state[12] = initialCounter
        for (i in 0 until 3) {
            state[13 + i] = littleEndianInt(nonce, i * 4)
        }

        val block = IntArray(16)
        val blockBytes = ByteArray(BLOCK_BYTES)
        var offset = 0
        while (offset < input.size) {
            permute(state, block)
            for (i in 0 until 16) {
                val value = block[i]
                blockBytes[i * 4] = (value and 0xFF).toByte()
                blockBytes[i * 4 + 1] = ((value ushr 8) and 0xFF).toByte()
                blockBytes[i * 4 + 2] = ((value ushr 16) and 0xFF).toByte()
                blockBytes[i * 4 + 3] = ((value ushr 24) and 0xFF).toByte()
            }
            val take = minOf(BLOCK_BYTES, input.size - offset)
            for (i in 0 until take) {
                output[outputOffset + offset + i] = (input[offset + i].toInt() xor blockBytes[i].toInt()).toByte()
            }
            offset += take
            state[12] = state[12] + 1
        }
    }

    private fun permute(input: IntArray, output: IntArray) {
        for (i in 0 until 16) output[i] = input[i]
        repeat(10) {
            quarterRound(output, 0, 4, 8, 12)
            quarterRound(output, 1, 5, 9, 13)
            quarterRound(output, 2, 6, 10, 14)
            quarterRound(output, 3, 7, 11, 15)
            quarterRound(output, 0, 5, 10, 15)
            quarterRound(output, 1, 6, 11, 12)
            quarterRound(output, 2, 7, 8, 13)
            quarterRound(output, 3, 4, 9, 14)
        }
        for (i in 0 until 16) output[i] = output[i] + input[i]
    }

    private fun quarterRound(a: IntArray, ia: Int, ib: Int, ic: Int, id: Int) {
        a[ia] += a[ib]
        a[id] = (a[id] xor a[ia]).rotateLeft(16)
        a[ic] += a[id]
        a[ib] = (a[ib] xor a[ic]).rotateLeft(12)
        a[ia] += a[ib]
        a[id] = (a[id] xor a[ia]).rotateLeft(8)
        a[ic] += a[id]
        a[ib] = (a[ib] xor a[ic]).rotateLeft(7)
    }

    private fun littleEndianInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
