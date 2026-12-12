package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * The grouping the shell shows above a drive's file list.
 *
 * This is a projection, not a second source of truth. Every file uploaded by the JVM build carries
 * `folderPath` and `folderId` inside its manifest caption, so the groups a user already has can be
 * read straight out of the files that are already in the channel - no index, no migration, nothing
 * written back. That is the whole reason this can be added to the iOS build without the Room
 * database the Android version uses.
 *
 * What is stored here is only the part that cannot be derived: names the user renamed locally, and
 * an empty group they created before uploading into it. Both are merged over whatever the manifests
 * report, so a rename wins locally while a path that appeared on another device still shows up.
 */
internal class IosFileGroups(private val directories: IosStorageDirectories) {

    @Serializable
    internal data class Group(
        /** The drive this group belongs to: the same path can exist in two drives. */
        val chatId: Long,
        /** The path itself, e.g. "Photos/2024" - also its identity within the drive. */
        val path: String,
        /** Overrides the last path segment when the user renamed the group here. */
        val displayName: String = "",
        /** Created locally with no files in it yet; keeps an empty group from disappearing. */
        val pinned: Boolean = false,
    )

    @Serializable
    private data class Payload(
        val version: Int = VERSION,
        val groups: List<Group> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cached: Payload? = null

    fun groups(chatId: Long): List<Group> = read().groups.filter { it.chatId == chatId }

    /** Adds an empty group, so a user can create one before having anything to put in it. */
    fun pin(chatId: Long, path: String) {
        val clean = normalise(path) ?: return
        if (read().groups.any { it.chatId == chatId && it.path == clean }) return
        write(read().copy(groups = read().groups + Group(chatId = chatId, path = clean, pinned = true)))
    }

    fun unpin(chatId: Long, path: String) {
        val clean = normalise(path) ?: return
        write(read().copy(groups = read().groups.filterNot { it.chatId == chatId && it.path == clean }))
    }

    /** Renames a group locally; the files keep their original path in the channel. */
    fun rename(chatId: Long, path: String, displayName: String) {
        val clean = normalise(path) ?: return
        val name = displayName.trim()
        val next = read().groups.toMutableList()
        val index = next.indexOfFirst { it.chatId == chatId && it.path == clean }
        when {
            index >= 0 -> next[index] = next[index].copy(displayName = name)
            // A rename of a group that only exists because files are in it: record the override
            // rather than losing it the moment the user navigates away.
            name.isNotEmpty() -> next += Group(chatId = chatId, path = clean, displayName = name)
        }
        write(read().copy(groups = next))
    }

    /** The name to show for a path: the local override, else its last segment. */
    fun displayNameOf(chatId: Long, path: String): String {
        read().groups.firstOrNull { it.chatId == chatId && it.path == path }
            ?.displayName?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        return path.substringAfterLast('/').ifEmpty { path }
    }

    /**
     * Trims a path to the shape the JVM build writes: no leading, trailing or doubled separators.
     *
     * Returns null for an empty result so callers cannot create a group with no name - the JVM
     * build uses the empty string for "drive root", and a root group would duplicate the list.
     */
    fun normalise(path: String): String? {
        val clean = path.trim()
            .split('/')
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")
        return clean.ifEmpty { null }
    }

    private fun read(): Payload {
        cached?.let { return it }
        val bytes = readBytes(path()) ?: return Payload().also { cached = it }
        val parsed = runCatching { json.decodeFromString<Payload>(bytes.decodeToString()) }
            .getOrElse {
                SafeLog.w(TAG, "groups unreadable; using defaults")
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
    }.onFailure { SafeLog.w(TAG, "could not save groups", it) }.let { }

    private fun path(): String = directories.datastore + "/groups.json"

    private companion object {
        const val TAG = "IosFileGroups"
        const val VERSION: Int = 1
    }
}
