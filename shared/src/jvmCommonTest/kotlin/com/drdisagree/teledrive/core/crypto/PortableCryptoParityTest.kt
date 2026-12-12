package com.drdisagree.teledrive.core.crypto

import com.drdisagree.teledrive.data.remote.telegram.ManifestCodec
import com.drdisagree.teledrive.data.remote.telegram.PortableManifestCodec
import com.drdisagree.teledrive.data.remote.telegram.RemoteFileManifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Pins the pure-Kotlin crypto the Apple target uses against the `javax.crypto` code the JVM builds
 * use.
 *
 * A file sealed on an iPhone has to open on the desktop and the other way round, and a key backup
 * made on one has to restore on the other. Nothing in the type system enforces that, and the failure
 * mode is the worst kind: the app keeps working and the data is gone. So the bytes are compared in
 * both directions rather than "it round trips".
 */
class PortableCryptoParityTest {

    private val streamCrypto = StreamCrypto()
    private val passphraseKdf = PassphraseKdf()
    private val portable = EncryptedStream()

    /** Deterministic bytes, so a failure names the same inputs every run. */
    private val random: (Int) -> ByteArray = { size -> ByteArray(size) { (it * 7 + 3).toByte() } }

    private val key = ByteArray(32) { (it * 5 + 11).toByte() }
    private val salt8 = ByteArray(8) { (it * 3 + 1).toByte() }

    // --- AES-GCM

    @Test
    fun `the JVM opens what the portable cipher sealed`() {
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val plaintext = "the same bytes on both sides".encodeToByteArray()

        val sealedOnIos = AesGcm.seal(key, nonce, plaintext)
        assertArrayEquals(plaintext, streamCrypto.decryptBytes(key, nonce + sealedOnIos))
    }

    @Test
    fun `the portable cipher opens what the JVM sealed`() {
        val plaintext = ByteArray(37) { (it * 13).toByte() }

        val sealedOnJvm = streamCrypto.encryptBytes(key, plaintext)
        val nonce = sealedOnJvm.copyOfRange(0, 12)
        val body = sealedOnJvm.copyOfRange(12, sealedOnJvm.size)
        assertArrayEquals(plaintext, AesGcm.open(key, nonce, body))
    }

    @Test
    fun `both ciphers produce identical bytes for the same nonce`() {
        for (size in listOf(1, 15, 16, 17, 32, 100, 4096)) {
            val nonce = ByteArray(12) { (it * 11 + 2).toByte() }
            val plaintext = ByteArray(size) { (it * 31).toByte() }
            assertArrayEquals(
                "size $size",
                javaxGcmSeal(key, nonce, plaintext),
                nonce + AesGcm.seal(key, nonce, plaintext)
            )
        }
    }

    @Test
    fun `a tampered tag is rejected`() {
        val nonce = ByteArray(12) { it.toByte() }
        val sealed = AesGcm.seal(key, nonce, "payload".encodeToByteArray())
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        assertRejected { AesGcm.open(key, nonce, sealed) }
    }

    @Test
    fun `the tag covers the aad`() {
        val nonce = ByteArray(12) { it.toByte() }
        val aad = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 1)
        val sealed = AesGcm.seal(key, nonce, "payload".encodeToByteArray(), aad)

        assertArrayEquals("payload".encodeToByteArray(), AesGcm.open(key, nonce, sealed, aad))
        assertRejected { AesGcm.open(key, nonce, sealed, byteArrayOf(0, 0, 0, 2, 0, 0, 0, 0, 1)) }
    }

    // --- SHA-256 and PBKDF2

    @Test
    fun `sha256 matches the JVM digest`() {
        // The lengths around 55/56 straddle the single- vs double-block padding path.
        for (text in listOf("", "abc", "a".repeat(55), "a".repeat(56), "a".repeat(64), "a".repeat(1000))) {
            val bytes = text.encodeToByteArray()
            assertArrayEquals(
                "length ${bytes.size}",
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes),
                Sha256.digest(bytes)
            )
        }
    }

    @Test
    fun `pbkdf2 matches the JVM derivation`() {
        val salt = ByteArray(16) { (it * 9 + 4).toByte() }
        // A low iteration count: the question here is the algorithm, not the cost.
        for (passphrase in listOf("ascii", "café", "中文口令", "пароль", "🔑 emoji")) {
            assertArrayEquals(
                passphrase,
                passphraseKdf.deriveKey(passphrase.toCharArray(), salt, 1000),
                PortablePassphraseKdf(random).deriveKey(passphrase.toCharArray(), salt, 1000)
            )
        }
    }

    // --- the chunked container

    @Test
    fun `the JVM reads a container the portable stream wrote`() {
        for (size in listOf(1, 100, CHUNK - 1, CHUNK, CHUNK + 1)) {
            val plaintext = ByteArray(size) { (it * 17).toByte() }
            val container = portable.encryptStream(key, salt8, plaintext)

            val output = ByteArrayOutputStream()
            streamCrypto.decryptStream(key, container.inputStream(), output)
            assertArrayEquals("size $size", plaintext, output.toByteArray())
        }
    }

    @Test
    fun `the portable stream reads a container the JVM wrote`() {
        for (size in listOf(1, 100, CHUNK, CHUNK + 1)) {
            val plaintext = ByteArray(size) { (it * 19).toByte() }
            val output = ByteArrayOutputStream()
            streamCrypto.encryptStream(key, plaintext.inputStream(), output)

            assertArrayEquals("size $size", plaintext, portable.decryptStream(key, output.toByteArray()))
        }
    }

    @Test
    fun `both containers agree on header, salt and size arithmetic`() {
        // CHUNK + 5 forces one full frame and one short final frame, which is where a frame-count
        // difference between the two implementations would show up as a length mismatch.
        val plaintext = ByteArray(CHUNK + 5) { it.toByte() }
        val container = portable.encryptStream(key, salt8, plaintext)

        assertArrayEquals(
            salt8,
            streamCrypto.saltOf(container.copyOfRange(0, portable.headerSize()))
        )
        assertEquals(streamCrypto.headerSize(), portable.headerSize())
        assertEquals(streamCrypto.storedSize(plaintext.size.toLong()), container.size.toLong())
        assertEquals(streamCrypto.frameIndexOf(CHUNK.toLong()), portable.frameIndexOf(CHUNK.toLong()))
        assertEquals(streamCrypto.frameStart(2), portable.frameStart(2))
        assertEquals(
            streamCrypto.frameStoredSize(plaintext.size),
            portable.frameStoredSize(plaintext.size)
        )
    }

    @Test
    fun `an empty file round trips through both implementations`() {
        val container = portable.encryptStream(key, salt8, ByteArray(0))
        assertEquals(0, portable.decryptStream(key, container).size)

        val output = ByteArrayOutputStream()
        streamCrypto.decryptStream(key, container.inputStream(), output)
        assertEquals(0, output.size())
    }

    @Test
    fun `a container with a dropped chunk is rejected by both`() {
        val plaintext = ByteArray(CHUNK + 5) { (it * 23).toByte() }
        val container = portable.encryptStream(key, salt8, plaintext)
        // Cutting at the start of frame 1 leaves one complete frame whose length prefix does not
        // carry FINAL_FLAG. Both readers therefore keep reading and hit the end of the input, which
        // is the honest outcome: a truncated container must never open as a shorter file.
        val firstFrameEnd = portable.frameStart(1).toInt()
        val truncated = container.copyOfRange(0, firstFrameEnd)

        assertRejected { portable.decryptStream(key, truncated) }
        // The JVM reader reports the same condition as an EOFException, not an
        // IllegalArgumentException, so it needs its own expectation rather than a shared one.
        try {
            streamCrypto.decryptStream(key, truncated.inputStream(), ByteArrayOutputStream())
            throw AssertionError("the JVM reader accepted a truncated container")
        } catch (expected: java.io.EOFException) {
            // Rejected, as it should be.
        }
    }

    // --- the key backup

    @Test
    fun `a backup written by the portable codec restores on the JVM`() {
        val contentKey = ByteArray(32) { (it * 7).toByte() }
        val blob = PortableKeyBackupCodec(PortablePassphraseKdf(random), portable, random)
            .encode(contentKey, "correct horse battery".toCharArray(), hint = "the usual one")

        val restored = KeyBackupCodec(passphraseKdf, streamCrypto)
            .decode(blob, "correct horse battery".toCharArray())
        assertArrayEquals(contentKey, restored)
    }

    @Test
    fun `a backup written by the JVM restores on the portable codec`() {
        val contentKey = ByteArray(32) { (it * 11).toByte() }
        val blob = KeyBackupCodec(passphraseKdf, streamCrypto)
            .encode(contentKey, "another passphrase".toCharArray(), hint = "hint")

        val portableCodec = PortableKeyBackupCodec(PortablePassphraseKdf(random), portable, random)
        assertArrayEquals(contentKey, portableCodec.decode(blob, "another passphrase".toCharArray()))
        assertEquals("hint", portableCodec.readInfo(blob)?.hint)
        assertEquals("hint", KeyBackupCodec(passphraseKdf, streamCrypto).readInfo(blob)?.hint)
    }

    @Test
    fun `the portable codec rejects a wrong passphrase and corrupt input`() {
        val codec = PortableKeyBackupCodec(PortablePassphraseKdf(random), portable, random)
        val blob = codec.encode(ByteArray(32) { it.toByte() }, "right".toCharArray(), null)

        assertNull(codec.decode(blob, "wrong".toCharArray()))
        assertNull(codec.decode(ByteArray(64) { 1 }, "right".toCharArray()))
        assertNull(codec.readInfo(ByteArray(4) { 0 }))
        // The same shrug on the JVM side, so a bad backup fails identically everywhere.
        assertNull(KeyBackupCodec(passphraseKdf, streamCrypto).decode(ByteArray(64) { 1 }, "right".toCharArray()))
    }

    // --- the manifest caption

    @Test
    fun `a caption written by the portable codec decodes on the JVM`() {
        val keys = FixedKeys(key)
        val manifest = sampleManifest(encrypted = true)
        val caption = PortableManifestCodec(portable, keys, random).encode(manifest, encrypt = true)

        assertTrue(caption.startsWith("tde1:"))
        val decoded = ManifestCodec(streamCrypto, keys).decode(caption)
        assertNotNull(decoded)
        assertEquals(manifest.name, decoded!!.name)
        assertEquals(manifest.sizeBytes, decoded.sizeBytes)
        assertEquals(manifest.mimeType, decoded.mimeType)
        assertTrue(decoded.encrypted)
    }

    @Test
    fun `a caption written by the JVM decodes on the portable codec`() {
        val keys = FixedKeys(key)
        val manifest = sampleManifest(encrypted = false)
        val portableCodec = PortableManifestCodec(portable, keys, random)

        val plain = ManifestCodec(streamCrypto, keys).encode(manifest, encrypt = false)
        assertTrue(plain.startsWith("td1:"))
        assertEquals(manifest.name, portableCodec.decode(plain)?.name)
        assertTrue(portableCodec.decode(plain)?.encrypted == false)

        val sealed = ManifestCodec(streamCrypto, keys).encode(manifest, encrypt = true)
        assertTrue(sealed.startsWith("tde1:"))
        assertEquals(manifest.name, portableCodec.decode(sealed)?.name)
        assertTrue(portableCodec.isEncryptedManifest(sealed))
        assertTrue(!portableCodec.isLocked(sealed))
    }

    @Test
    fun `a sealed caption is locked when this device has no key`() {
        val caption = PortableManifestCodec(portable, FixedKeys(key), random)
            .encode(sampleManifest(encrypted = true), encrypt = true)

        val keyless = PortableManifestCodec(portable, FixedKeys(null), random)
        assertTrue(keyless.isEncryptedManifest(caption))
        assertTrue(keyless.isLocked(caption))
        // Not an error: the file is listed as locked rather than crashing the page.
        assertNull(keyless.decode(caption))

        val withKey = PortableManifestCodec(portable, FixedKeys(key), random)
        assertTrue(!withKey.isLocked(caption))
        assertNotNull(withKey.decode(caption))
    }

    // --- helpers

    private fun javaxGcmSeal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, nonce)
        )
        return nonce + cipher.doFinal(plaintext)
    }

    private fun sampleManifest(encrypted: Boolean) = RemoteFileManifest(
        fileId = "0123456789abcdef0123456789abcdef",
        name = "holiday.mov",
        folderPath = "/clips",
        mimeType = "video/quicktime",
        sizeBytes = 123456,
        encrypted = encrypted,
        createdAt = 1_700_000_000_000L,
        modifiedAt = 1_700_000_100_000L,
        width = 1920,
        height = 1080
    )

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return
        }
        throw AssertionError("expected IllegalArgumentException")
    }

    /** A [WrappedKeyRepository] holding one fixed key, or none at all. */
    private class FixedKeys(private val held: ByteArray?) : WrappedKeyRepository {
        override fun getOrCreate(name: String, sizeBytes: Int): ByteArray = held ?: ByteArray(sizeBytes)
        override fun wasRecreated(name: String): Boolean = false
        override fun get(name: String): ByteArray? = held
        override fun exists(name: String): Boolean = held != null
        override fun store(name: String, key: ByteArray) = Unit
    }

    private companion object {
        /** Mirrors `EncryptedStream.CHUNK_SIZE`, which is internal to the file container. */
        const val CHUNK = 1024 * 1024
    }
}
