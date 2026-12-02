package com.drdisagree.teledrive.core.crypto

/**
 * [CredentialCipher] backed by a root key that the platform secure store holds.
 *
 * Upstream's desktop and Android ciphers ask the OS keystore to wrap each value directly. On iOS
 * the equivalent is one Keychain item: read it once at launch, then encrypt everything under keys
 * derived from it. That keeps a single item to migrate and means losing the Keychain entry loses
 * every derived key at once instead of leaving half-decryptable state behind.
 *
 * Format is ChaCha20's own: `nonce[12] || ciphertext`. A fresh nonce is generated per encryption,
 * so encrypting the same credentials twice never produces the same bytes.
 *
 * [randomNonce] has no default on purpose. Reusing a nonce under one key leaks the keystream and
 * exposes both plaintexts, so the source must be a real CSPRNG supplied by the platform
 * (`SecRandomCopyBytes` on Apple, `SecureRandom` on the JVM). A default here would eventually be
 * satisfied with `kotlin.random.Random`, which is a linear PRNG and would be a silent catastrophe.
 */
class RootKeyCredentialCipher(
    rootKey: ByteArray,
    private val randomNonce: (size: Int) -> ByteArray
) : CredentialCipher {

    private val encryptionKey: ByteArray =
        KeyDerivation.derive(rootKey, KeyDerivation.Labels.CREDENTIALS, ChaCha20.KEY_BYTES)

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val nonce = randomNonce(ChaCha20.NONCE_BYTES)
        require(nonce.size == ChaCha20.NONCE_BYTES) {
            "nonce source returned ${nonce.size} bytes, expected ${ChaCha20.NONCE_BYTES}"
        }
        return ChaCha20.seal(encryptionKey, nonce, plaintext)
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray =
        ChaCha20.open(encryptionKey, ciphertext)
}

/**
 * Yields the TDLib session database key from the same root key.
 *
 * Upstream mints a random key, wraps it, and deletes an unusable database when the wrapped copy
 * cannot be unwrapped. Deriving instead means the key is always reproducible from Keychain, so a
 * database either matches or does not exist; there is no wrapped artifact to lose.
 */
class RootKeyTdlibDatabaseKeyProvider(rootKey: ByteArray) {

    private val databaseKey: ByteArray =
        KeyDerivation.derive(rootKey, KeyDerivation.Labels.TDLIB_DATABASE, 32)

    /** A copy, because TDLib keeps the array it is handed. */
    fun databaseKey(): ByteArray = databaseKey.copyOf()
}
