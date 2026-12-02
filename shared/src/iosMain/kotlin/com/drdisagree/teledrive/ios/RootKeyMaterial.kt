package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.crypto.ChaCha20
import com.drdisagree.teledrive.core.telegram.tdjson.base64Decode
import com.drdisagree.teledrive.core.telegram.tdjson.base64Encode

/**
 * The root key every other secret is derived from, carried as base64 text.
 *
 * Base64 rather than a `ByteArray`: `ByteArray` exports to Objective-C as `KotlinByteArray`, whose
 * Swift initialiser and subscript have no stable spelling to code against without Xcode, and a
 * mismatch would only appear at build time in CI. A `String` crosses the bridge as a plain
 * `NSString` and cannot be got wrong.
 *
 * A key is regenerated only when the stored text exists but decodes to the wrong length. That is
 * not silent data loss: it is the same state upstream calls a recreated key, and it means an
 * unreadable Keychain item leaves the app starting with a fresh session instead of crashing on
 * launch. The caller re-stores [base64] so the new key survives the next launch.
 */
internal class RootKeyMaterial private constructor(
    val bytes: ByteArray,
    val base64: String,
    val wasRecreated: Boolean
) {

    companion object {

        /** 32 bytes is what ChaCha20 takes as a key, and what TDLib is handed as a session key. */
        const val SIZE_BYTES: Int = ChaCha20.KEY_BYTES

        /**
         * Decodes [stored], or invents a key with [randomBytes] when nothing usable is stored.
         *
         * [randomBytes] is a parameter so the regeneration path stays testable without a platform
         * entropy source; the facade passes the real one.
         */
        fun resolve(stored: String, randomBytes: (Int) -> ByteArray): RootKeyMaterial {
            val decoded = runCatching { stored.trim().base64Decode() }.getOrNull()
            if (decoded != null && decoded.size == SIZE_BYTES) {
                return RootKeyMaterial(decoded, stored.trim(), wasRecreated = false)
            }

            val fresh = randomBytes(SIZE_BYTES)
            require(fresh.size == SIZE_BYTES) {
                "random source returned ${fresh.size} bytes, expected $SIZE_BYTES"
            }
            return RootKeyMaterial(fresh, fresh.base64Encode(), wasRecreated = true)
        }
    }
}
