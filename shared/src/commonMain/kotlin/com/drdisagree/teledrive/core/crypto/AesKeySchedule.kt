package com.drdisagree.teledrive.core.crypto

/**
 * AES block encryption with the standard key schedule, in plain Kotlin.
 *
 * Paired with [AesGcm]; see the reasoning there for why the cipher is written out instead of
 * bound to a platform framework. Only the forward direction is needed: GCM uses AES for both the
 * counter stream and the tag mask, never in decrypt mode.
 *
 * The S-box and its tables are computed at class-load time from the field definition rather than
 * typed in as 512 literal bytes. That trades a few microseconds of startup for the property that a
 * transcription error is impossible - and a single wrong S-box entry would still produce output
 * that round-trips perfectly against itself while failing against every other implementation.
 */
internal object AesKeySchedule {

    private const val BLOCK_BYTES = AesGcm.BLOCK_BYTES

    fun expand(key: ByteArray): ByteArray {
        val rounds = when (key.size) {
            16 -> 10
            24 -> 12
            32 -> 14
            else -> throw IllegalArgumentException("AES key must be 16, 24 or 32 bytes")
        }
        val words = (rounds + 1) * 4
        val schedule = ByteArray(words * 4)
        key.copyInto(schedule, 0, 0, key.size)

        val keyWords = key.size / 4
        var temp = ByteArray(4)
        var rconIndex = 0
        var i = keyWords
        while (i < words) {
            for (k in 0 until 4) temp[k] = schedule[(i - 1) * 4 + k]
            if (i % keyWords == 0) {
                // RotWord, SubWord, then the round constant.
                val first = temp[0]
                temp[0] = SUB_BOX[temp[1].toInt() and 0xFF]
                temp[1] = SUB_BOX[temp[2].toInt() and 0xFF]
                temp[2] = SUB_BOX[temp[3].toInt() and 0xFF]
                temp[3] = SUB_BOX[first.toInt() and 0xFF]
                temp[0] = (temp[0].toInt() xor RCON[rconIndex++].toInt()).toByte()
            } else if (keyWords > 6 && i % keyWords == 4) {
                for (k in 0 until 4) temp[k] = SUB_BOX[temp[k].toInt() and 0xFF]
            }
            for (k in 0 until 4) {
                schedule[i * 4 + k] = (schedule[(i - keyWords) * 4 + k].toInt() xor temp[k].toInt()).toByte()
            }
            i++
        }
        return schedule
    }

    fun encryptBlock(schedule: ByteArray, input: ByteArray): ByteArray {
        val out = ByteArray(BLOCK_BYTES)
        encryptBlock(schedule, input, out)
        return out
    }

    /**
     * Encrypts [input] into [out], 16 bytes each.
     *
     * State layout follows the usual column-major reading: byte 4*c+r of the block is row r,
     * column c. MixColumns is therefore applied to the four bytes at 4*c..4*c+3.
     */
    fun encryptBlock(schedule: ByteArray, input: ByteArray, out: ByteArray) {
        val state = ByteArray(BLOCK_BYTES)
        for (i in 0 until BLOCK_BYTES) {
            state[i] = (input[i].toInt() xor schedule[i].toInt()).toByte()
        }

        val rounds = schedule.size / 16 - 1
        var round = 1
        while (round <= rounds) {
            val base = round * 16
            // SubBytes + ShiftRows, fused: each output byte is one S-box lookup at its rotated source.
            val t = ByteArray(BLOCK_BYTES)
            for (c in 0 until 4) {
                for (r in 0 until 4) {
                    val src = 4 * ((c + r) % 4) + r
                    t[4 * c + r] = SUB_BOX[state[src].toInt() and 0xFF]
                }
            }
            // MixColumns, skipped on the last round.
            if (round != rounds) {
                for (c in 0 until 4) {
                    val a0 = t[4 * c].toInt() and 0xFF
                    val a1 = t[4 * c + 1].toInt() and 0xFF
                    val a2 = t[4 * c + 2].toInt() and 0xFF
                    val a3 = t[4 * c + 3].toInt() and 0xFF
                    t[4 * c] = (mul2(a0) xor mul3(a1) xor a2 xor a3).toByte()
                    t[4 * c + 1] = (a0 xor mul2(a1) xor mul3(a2) xor a3).toByte()
                    t[4 * c + 2] = (a0 xor a1 xor mul2(a2) xor mul3(a3)).toByte()
                    t[4 * c + 3] = (mul3(a0) xor a1 xor a2 xor mul2(a3)).toByte()
                }
            }
            for (i in 0 until BLOCK_BYTES) {
                state[i] = (t[i].toInt() xor schedule[base + i].toInt()).toByte()
            }
            round++
        }
        state.copyInto(out, 0, 0, BLOCK_BYTES)
    }

    private fun mul2(value: Int): Int {
        val shifted = value shl 1
        return if (value and 0x80 != 0) (shifted xor 0x1B) and 0xFF else shifted and 0xFF
    }

    private fun mul3(value: Int): Int = mul2(value) xor value

    /**
     * The S-box derived from the multiplicative inverse in GF(2^8) followed by the affine
     * transform. Built once; the cost is negligible next to one file transfer.
     */
    private val SUB_BOX: ByteArray = ByteArray(256).also { box ->
        for (value in 0 until 256) {
            val inverse = if (value == 0) 0 else fieldInverse(value)
            box[value] = affine(inverse)
        }
    }

    private fun fieldInverse(value: Int): Int {
        // value^254 == value^-1 in GF(2^8), and it also handles value == 1 in one pass.
        var result = 1
        var base = value
        var exponent = 254
        while (exponent > 0) {
            if (exponent and 1 == 1) result = fieldMultiply(result, base)
            base = fieldMultiply(base, base)
            exponent = exponent ushr 1
        }
        return result
    }

    private fun fieldMultiply(a: Int, b: Int): Int {
        var left = a
        var right = b
        var product = 0
        while (right > 0) {
            if (right and 1 == 1) product = product xor left
            left = mul2(left)
            right = right ushr 1
        }
        return product and 0xFF
    }

    /** `b XOR rotl(b,1) XOR rotl(b,2) XOR rotl(b,3) XOR rotl(b,4) XOR 0x63`. */
    private fun affine(value: Int): Byte {
        var result = value
        var rotated = value
        repeat(4) {
            rotated = ((rotated shl 1) or (rotated ushr 7)) and 0xFF
            result = result xor rotated
        }
        return ((result xor 0x63) and 0xFF).toByte()
    }

    private val RCON = intArrayOf(
        0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36
    )
}
