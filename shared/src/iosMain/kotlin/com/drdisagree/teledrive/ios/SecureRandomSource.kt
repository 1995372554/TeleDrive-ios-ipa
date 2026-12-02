package com.drdisagree.teledrive.ios

/**
 * Supplies cryptographically secure random bytes.
 *
 * An interface rather than a `(Int) -> ByteArray` lambda: Kotlin function types do not bridge to
 * Objective-C as blocks in a way Swift can implement reliably, whereas a protocol maps to a Swift
 * type the shell can conform to. Nonce reuse would leak keystream and expose plaintext, so the
 * source is a required constructor argument with no default.
 */
interface SecureRandomSource {

    /** Returns exactly [size] cryptographically secure random bytes. */
    fun nextBytes(size: Int): ByteArray
}
