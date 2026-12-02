package com.drdisagree.teledrive.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.arc4random_buf

/**
 * The CSPRNG behind every derived key and every ChaCha20 nonce.
 *
 * `arc4random_buf` is the kernel-backed generator Darwin exposes from `<stdlib.h>`. It is used
 * instead of hand-rolling anything, and instead of threading a Swift callback through the facade:
 * a nonce that repeats under the same key leaks the keystream and exposes both plaintexts, and the
 * cost of getting a bridged random source subtly wrong is silent, permanent key compromise.
 *
 * Randomness therefore never crosses the Swift boundary at all, which also removes the only place
 * where the shell would have had to build a Kotlin `ByteArray` by hand.
 */
@OptIn(ExperimentalForeignApi::class)
internal object Arc4RandomSource : SecureRandomSource {

    override fun nextBytes(size: Int): ByteArray {
        require(size >= 0) { "size must not be negative: $size" }
        if (size == 0) return ByteArray(0)
        val buffer = ByteArray(size)
        // A empty array has no address to pin, hence the early return above.
        buffer.usePinned { pinned ->
            arc4random_buf(pinned.addressOf(0), size.convert())
        }
        return buffer
    }
}
