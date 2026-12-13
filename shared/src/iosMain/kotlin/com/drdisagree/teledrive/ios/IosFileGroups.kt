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
        /**
         * When the folder itself was moved to the trash.
         *
         * A folder has no message of its own, so the only way an empty one can be trashed and then
         * restored is to remember it here. A folder that still holds files is trashed by trashing
         * them, and this field then only carries the moment for the trash screen to group by.
         */
        val trashedAt: Long? = null,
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

    /** The folders that belong in a listing: trashed ones are gone from the drive until restored. */
    fun groups(chatId: Long): List<Group> =
        read().groups.filter { it.chatId == chatId && it.trashedAt == null }

    /** The folders sitting in the trash, newest first. */
    fun trashedGroups(chatId: Long): List<Group> = read().groups
        .filter { it.chatId == chatId && it.trashedAt != null }
        .sortedByDescending { it.trashedAt ?: 0L }

    /** Adds an empty group, so a user can create one before having anything to put in it. */
    fun pin(chatId: Long, path: String) {
        val clean = normalise(path) ?: return
        val next = read().groups.toMutableList()
        val index = next.indexOfFirst { it.chatId == chatId && it.path == clean }
        if (index >= 0) {
            // Re-creating a trashed folder restores it in place rather than producing a second row
            // with the same path.
            next[index] = next[index].copy(pinned = true, trashedAt = null)
            write(read().copy(groups = next))
            return
        }
        write(read().copy(groups = next + Group(chatId = chatId, path = clean, pinned = true)))
    }

    fun unpin(chatId: Long, path: String) {
        val clean = normalise(path) ?: return
        write(read().copy(groups = read().groups.filterNot { it.chatId == chatId && it.path == clean }))
    }

    /**
     * Marks a folder as trashed, keeping whatever local name it had.
     *
     * Recorded for every trashed folder, not only empty ones: the trash screen needs to know which
     * folders were deleted as a unit in order to offer "restore everything under it" instead of a
     * pile of loose files.
     */
    fun trash(chatId: Long, path: String, stamp: Long) {
        val clean = normalise(path) ?: return
        val next = read().groups.toMutableList()
        val index = next.indexOfFirst { it.chatId == chatId && it.path == clean }
        if (index >= 0) next[index] = next[index].copy(trashedAt = stamp)
        else next += Group(chatId = chatId, path = clean, trashedAt = stamp)
        write(read().copy(groups = next))
    }

    /** Brings a folder back from the trash, keeping it pinned so an empty one stays visible. */
    fun restore(chatId: Long, path: String) {
        val clean = normalise(path) ?: return
        val next = read().groups.toMutableList()
        val index = next.indexOfFirst { it.chatId == chatId && it.path == clean }
        if (index < 0) return
        next[index] = next[index].copy(trashedAt = null, pinned = true)
        write(read().copy(groups = next))
    }

    /** Does this folder still exist in the drive, as opposed to only in the trash? */
    fun isTrashed(chatId: Long, path: String): Boolean {
        val clean = normalise(path) ?: return false
        return read().groups.any { it.chatId == chatId && it.path == clean && it.trashedAt != null }
    }

    /**
     * Follows a folder that was renamed or moved.
     *
     * Both the renamed path and everything under it move: a local display name is attached to a
     * path, and a path that no longer exists would resurface the old folder the moment it is
     * listed again. Longest prefix first is unnecessary here because the map below rewrites each
     * entry once, from its own current path.
     */
    fun movePrefix(chatId: Long, from: String, to: String) {
        val source = normalise(from) ?: return
        val target = normalise(to)
        val next = read().groups.map { group ->
            if (group.chatId != chatId) return@map group
            val path = group.path
            val moved = when {
                path == source -> target
                path.startsWith("$source/") -> target?.let { it + path.removePrefix(source) }
                else -> null
            } ?: return@map group
            group.copy(path = moved)
        }
        write(read().copy(groups = next))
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
