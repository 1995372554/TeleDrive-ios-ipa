package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * The user's encryption preferences, mirroring the JVM `UserPreferences` fields that matter here.
 *
 * Only three values are needed, but they have to survive a relaunch or the setting is decorative:
 * [encryptFiles] decides whether the next upload is sealed, [encryptThumbnails] whether previews
 * are sealed too, and [keyBackupCreated] gates encryption on upload entirely.
 *
 * That last one is the important one and it is not a UI nicety. The JVM build refuses to encrypt
 * until a passphrase backup of the content key exists, for the reason the whole feature would
 * otherwise be a trap: the content key lives wrapped under the device root key, so losing the
 * device - or reinstalling - loses the key, and every sealed file becomes permanently unreadable.
 * A backup is the only way back. Enforcing the same rule here keeps the two clients consistent,
 * and keeps a user from sealing a drive on a phone that is about to be replaced.
 *
 * Stored as plain JSON under `datastore`: these are preferences, not secrets. The key material they
 * describe is elsewhere and stays sealed.
 */
internal class IosSettings(private val directories: IosStorageDirectories) {

    @Serializable
    private data class Payload(
        val version: Int = VERSION,
        /** Off by default, exactly like the JVM build; opt-in, never assumed. */
        val encryptFiles: Boolean = false,
        val encryptThumbnails: Boolean = false,
        val keyBackupCreated: Boolean = false,
        /**
         * The drive chat the key backup is kept in, learned the first time a backup is touched.
         *
         * Cached here rather than rediscovered on each launch: finding the storage chat means a
         * server search plus, on a cold start, waiting for the chat list to sync. Zero means
         * "not known yet" and lets the discovery path run once.
         */
        val storageChatId: Long = 0L,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cached: Payload? = null

    fun encryptFiles(): Boolean = read().encryptFiles

    fun encryptThumbnails(): Boolean = read().encryptThumbnails

    fun keyBackupCreated(): Boolean = read().keyBackupCreated

    /**
     * True only when a sealed upload is actually possible right now.
     *
     * Both conditions are required and neither is inferred from the other: a backup can exist while
     * the switch is off, and the switch can be on from an earlier session whose backup was later
     * deleted. Reading them together is what the transfer path asks.
     */
    fun shouldEncryptUploads(): Boolean = read().let { it.encryptFiles && it.keyBackupCreated }

    fun setEncryptFiles(enabled: Boolean) = write(read().copy(encryptFiles = enabled))

    fun setEncryptThumbnails(enabled: Boolean) = write(read().copy(encryptThumbnails = enabled))

    fun setKeyBackupCreated(created: Boolean) = write(read().copy(keyBackupCreated = created))

    fun storageChatId(): Long = read().storageChatId

    fun setStorageChatId(chatId: Long) = write(read().copy(storageChatId = chatId))

    private fun read(): Payload {
        cached?.let { return it }
        val bytes = readBytes(path()) ?: return Payload().also { cached = it }
        val parsed = runCatching { json.decodeFromString<Payload>(bytes.decodeToString()) }
            .getOrElse {
                // Unreadable preferences fall back to the safe defaults rather than failing the
                // launch: the worst case is an upload that is not sealed, which the user can
                // correct, while a crash here would take the whole app down.
                SafeLog.w(TAG, "settings unreadable; using defaults")
                Payload()
            }
            .takeIf { it.version == VERSION }
            ?: Payload()
        cached = parsed
        return parsed
    }

    private fun write(next: Payload) = runCatching {
        cached = next
        makeDirectory(directories.datastore)
        writeBytes(path(), json.encodeToString(next).encodeToByteArray())
    }.onFailure { SafeLog.w(TAG, "could not save settings", it) }.let { }

    private fun path(): String = directories.datastore + "/settings.json"

    private companion object {
        const val TAG = "IosSettings"

        /**
         * Bumped when the shape changes in a way a default cannot absorb. Deleting these costs the
         * user their switches, so this only moves for a breaking change.
         */
        const val VERSION: Int = 1
    }
}
