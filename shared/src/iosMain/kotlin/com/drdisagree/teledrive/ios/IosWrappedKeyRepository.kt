package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.crypto.CredentialCipher
import com.drdisagree.teledrive.core.crypto.CryptoKeys
import com.drdisagree.teledrive.core.crypto.KeyUnavailableException
import com.drdisagree.teledrive.core.crypto.WrappedKeyRepository
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import platform.Foundation.NSLock

/**
 * Key storage for the Apple build, shaped exactly like the JVM `FileWrappedKeyRepository`.
 *
 * The keys live in one file each, sealed by [credentialCipher], which is itself derived from the
 * Keychain root key. The JVM version leans on the platform keystore to wrap each value directly;
 * Keychain has no per-value equivalent here, so the wrapping is done in Kotlin under the one root
 * key. What matters for compatibility is not where the bytes sit but that the same [CryptoKeys]
 * names exist and that the content key can be exported through a passphrase backup.
 *
 * [RECREATABLE] is the same set the JVM class has, and for the same reason: a restored Keychain
 * leaves the disposable keys unusable, and minting them again costs a re-download rather than
 * data. The content key is deliberately absent - replacing it would silently orphan every file
 * already encrypted under it.
 *
 * ## Why an `NSLock` instead of `@Synchronized`
 *
 * `@Synchronized` is a JVM annotation. Kotlin/Native accepts it and then does nothing, so every
 * one of these methods would run unguarded on the same `HashMap`. Two uploads starting at once -
 * which is exactly what an impatient user does after the first one appears slow - would then mint
 * two different content keys and write them to the same path, and whichever lost the race would
 * have already sealed the caption of its file under a key that no longer exists on disk. The
 * symptom would be a file that lists fine and can never be opened again.
 *
 * The lock is reentrant-free on purpose (no call here nests), and it is held across the filesystem
 * write rather than only around the map, because the interleaving that matters is
 * "check the file, then write the file", not the map access in isolation.
 */
internal class IosWrappedKeyRepository(
    private val directories: IosStorageDirectories,
    private val cipher: CredentialCipher
) : WrappedKeyRepository {

    private val lock = NSLock()
    private val cache = mutableMapOf<String, ByteArray>()
    private val recreated = mutableSetOf<String>()

    override fun getOrCreate(name: String, sizeBytes: Int): ByteArray = withLock {
        cachedOrNull(name)?.let { return@withLock it }
        val path = keyPath(name)
        if (fileExists(path)) {
            val stored = runCatching { cipher.decrypt(requireBytes(path)) }.getOrNull()
            if (stored != null) {
                cache[name] = stored
                return@withLock stored
            }
            SafeLog.w(TAG, "Wrapped key $name cannot be unwrapped on this device")
            if (name !in RECREATABLE) throw KeyUnavailableException(name)
            removeFile(path)
            recreated += name
        }
        val fresh = Arc4RandomSource.nextBytes(sizeBytes)
        makeDirectory(parentOf(path))
        writeBytes(path, cipher.encrypt(fresh))
        cache[name] = fresh
        fresh
    }

    override fun wasRecreated(name: String): Boolean = withLock { name in recreated }

    /** Never mints: creating a key on a decryption path would make existing files unreadable. */
    override fun get(name: String): ByteArray? = withLock {
        cachedOrNull(name)?.let { return@withLock it }
        val path = keyPath(name)
        if (!fileExists(path)) return@withLock null
        runCatching { cipher.decrypt(requireBytes(path)) }
            .onFailure { SafeLog.w(TAG, "Wrapped key $name cannot be unwrapped") }
            .getOrNull()
            ?.also { cache[name] = it }
    }

    override fun exists(name: String): Boolean = get(name) != null

    override fun store(name: String, key: ByteArray) {
        withLock {
            val path = keyPath(name)
            makeDirectory(parentOf(path))
            writeBytes(path, cipher.encrypt(key))
            cache[name] = key
        }
    }

    /**
     * The cache must not outlive its file: wiping the keys directory on sign-out deletes the
     * wrapped keys, and a cached copy would then encrypt the next session with a key that no
     * longer exists on disk.
     */
    private fun cachedOrNull(name: String): ByteArray? {
        val cached = cache[name] ?: return null
        if (fileExists(keyPath(name))) return cached
        cache.remove(name)
        return null
    }

    /**
     * Runs [block] with the lock held, releasing it on any exception.
     *
     * Written out rather than as an extension so the `finally` is impossible to forget; a missed
     * unlock here would hang the first upload after the second concurrent one.
     */
    private inline fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    private fun keyPath(name: String): String = directories.keys + "/$name.bin"

    private fun parentOf(path: String): String = path.substringBeforeLast('/')

    private fun requireBytes(path: String): ByteArray =
        readBytes(path) ?: error("cannot read $path")

    private companion object {
        const val TAG = "IosWrappedKeyRepository"
        val RECREATABLE = setOf(
            CryptoKeys.TDLIB_DATABASE,
            CryptoKeys.THUMBNAIL,
            CryptoKeys.CACHE
        )
    }
}
