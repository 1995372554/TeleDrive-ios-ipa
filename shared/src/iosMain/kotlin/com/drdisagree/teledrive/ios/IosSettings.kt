package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * The user's encryption preferences.
 *
 * Only two switches matter now: [encryptFiles] decides whether the next upload is sealed, and
 * [keyBackupCreated] gates that on a backup existing at all.
 *
 * That second one is not a UI nicety. The JVM build refuses to encrypt until a passphrase backup of
 * the content key exists, because the feature would otherwise be a trap: the content key lives
 * wrapped under the device root key, so losing the device - or reinstalling - loses the key, and
 * every sealed file becomes permanently unreadable. A backup is the only way back.
 *
 * [backupChatId] is the channel the user picked to hold that backup. It is stored here rather than
 * rediscovered so the same channel is used on every launch; zero means "not chosen yet", which is
 * what the settings screen keys off to demand a choice before encryption can be turned on.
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
        val keyBackupCreated: Boolean = false,
        /** The channel chosen to hold the key backup; zero means "not chosen yet". */
        val backupChatId: Long = 0L,
        /**
         * The drive chat last seen as the account's storage chat.
         *
         * No longer decides where the backup goes; kept because the folder index and the rest of the
         * JVM-shaped paths still ask for it.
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

    fun keyBackupCreated(): Boolean = read().keyBackupCreated

    fun backupChatId(): Long = read().backupChatId

    /**
     * True only when a sealed upload is actually possible right now.
     *
     * All three conditions are required and none is inferred from another: a backup can exist while
     * the switch is off, and the switch can be on from an earlier session whose backup was later
     * deleted.
     */
    fun shouldEncryptUploads(): Boolean = read().let {
        it.encryptFiles && it.keyBackupCreated && it.backupChatId != 0L
    }

    fun setEncryptFiles(enabled: Boolean) = write(read().copy(encryptFiles = enabled))

    fun setKeyBackupCreated(created: Boolean) = write(read().copy(keyBackupCreated = created))

    fun setBackupChatId(chatId: Long) = write(read().copy(backupChatId = chatId))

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
         * user their switches, so this only moves for a breaking change. Dropping the thumbnail
         * switch is absorbable: an old file simply carries a key nothing reads.
         */
        const val VERSION: Int = 1
    }
}
