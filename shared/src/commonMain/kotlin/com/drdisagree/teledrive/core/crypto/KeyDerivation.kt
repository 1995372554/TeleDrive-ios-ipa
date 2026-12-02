package com.drdisagree.teledrive.core.crypto

/**
 * Derives stable subkeys from one root key held by the platform's secure store.
 *
 * The upstream design wraps a freshly minted random key in a file and protects it with the
 * platform keystore. On iOS that file dance is unnecessary: Keychain already holds the root key
 * across launches, so every derived key is reproducible and never has to be stored at all. Deriving
 * also survives a Keychain item being replaced, which is what makes a stale TDLib database
 * recoverable rather than fatal.
 *
 * Derivation is ChaCha20's keystream used as a PRF: the counter block starts with [label]'s ASCII
 * bytes zero-padded to twelve, so the same root key and label always yield the same output.
 */
object KeyDerivation {

    /**
     * Names a purpose. Two different labels under one root key never collide, which is what stops a
     * thumbnail key from ever standing in for the session database key.
     */
    object Labels {
        const val TDLIB_DATABASE = "tdlib-db"
        const val CREDENTIALS = "credentials"
        const val SESSION = "session"
    }

    /**
     * @param rootKey at least [ChaCha20.KEY_BYTES] bytes, from Keychain.
     * @param label a short ASCII purpose tag; longer than twelve bytes is truncated, which is safe
     *   because [Labels] values are all distinct within that prefix.
     */
    fun derive(rootKey: ByteArray, label: String, length: Int): ByteArray {
        require(rootKey.size >= ChaCha20.KEY_BYTES) { "root key must be at least ${ChaCha20.KEY_BYTES} bytes" }
        require(length > 0) { "length must be positive" }

        val nonce = ByteArray(ChaCha20.NONCE_BYTES)
        val labelBytes = label.encodeToByteArray()
        labelBytes.copyInto(nonce, endIndex = minOf(labelBytes.size, nonce.size))

        // Counter 1, not 0: RFC 8439 reserves 0 for the first message block, and keeping every
        // derivation off that counter means a derived key can never be confused with the first
        // block of a sealed blob produced under the root key itself.
        return ChaCha20.sealWithCounter(
            key = rootKey.copyOf(ChaCha20.KEY_BYTES),
            nonce = nonce,
            counter = 1,
            plaintext = ByteArray(length)
        ).copyOfRange(ChaCha20.NONCE_BYTES, ChaCha20.NONCE_BYTES + length)
    }
}
