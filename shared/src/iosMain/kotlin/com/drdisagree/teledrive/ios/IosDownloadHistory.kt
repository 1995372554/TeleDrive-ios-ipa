package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSLock

/**
 * One file this device has pulled out of a drive and kept.
 *
 * [localPath] is the readable plaintext copy, not TDLib's container: an encrypted download is
 * decrypted on the way in, so the path here is what the shell can hand to a viewer. That is also
 * what makes this record worth persisting instead of keeping the download in memory only - reopening
 * a drive used to forget every saved file, and the user had to download a 200 MB video again to
 * look at it twice.
 */
@Serializable
internal data class DownloadRecord(
    val remoteFileId: String,
    val fileName: String,
    /**
     * The absolute path older builds wrote here.
     *
     * Kept so an existing history still decodes, but nothing resolves a path from it any more: iOS
     * hands out a fresh container directory on reinstall, and a remembered absolute path then points
     * into a directory that is gone - which reads as "the download disappeared". See [storedName].
     */
    val localPath: String = "",
    /**
     * The name of the readable copy inside the downloads directory.
     *
     * A name survives a container change because the directory is joined at read time. Empty for a
     * record written before this field existed; [IosAppFacade] migrates those from [localPath].
     */
    val storedName: String = "",
    val sizeBytes: Long,
    val completedAtSeconds: Long,
    /** Which drive the file came from, so one drive's "already saved" list stays its own. */
    val chatId: Long = 0L,
)

@Serializable
private data class DownloadHistoryFile(
    val version: Int = DOWNLOADS_VERSION,
    val records: List<DownloadRecord> = emptyList(),
)

/**
 * Bumped when the record shape changes. A file written by a newer build is ignored rather than
 * half-decoded, which is the only safe reading of a format this small.
 *
 * Top-level rather than a companion constant on purpose: [DownloadHistoryFile] is a top-level class
 * and cannot see a class member, and the compiler says so.
 */
private const val DOWNLOADS_VERSION: Int = 1

/**
 * The files downloaded on this device, in a small JSON file next to the drive cache.
 *
 * Deliberately not part of [IosDriveCache]: that file holds what the channel says, this one holds
 * what this device did, and clearing a drive's cached listing (the manual refresh) must not make
 * every saved file look unsaved again.
 *
 * Records are dropped when the file behind them is gone - iOS deletes the app's Documents
 * directory on an uninstall, and a container restored from a backup can come back without the
 * payload. A row that says "downloaded" and then fails to open is worse than a row that offers the
 * download again, so [load] prunes on the way out rather than trusting the file.
 */
internal class IosDownloadHistory(private val directories: IosStorageDirectories) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Kept between calls: the list publishes on every page, and this is read on each publish. */
    private var memo: MutableMap<String, DownloadRecord>? = null

    /**
     * Guards [memo] and the file behind it.
     *
     * Two downloads finishing at the same moment each read the history, add their own record and
     * write the whole file back - the second write then left out the first one's record, and the
     * save was gone after the next launch. The same overlap is what made the fixed-name temporary
     * file race (see [writeBytes]). An `NSLock`, the primitive every other store in this module
     * uses, keeps the read-modify-write whole.
     */
    private val lock = NSLock()

    fun load(): Map<String, DownloadRecord> = withLock { loadLocked() }

    private fun loadLocked(): Map<String, DownloadRecord> {
        memo?.let { return it }
        val loaded = readFile()
        if (loaded == null) {
            return HashMap<String, DownloadRecord>().also { memo = it }
        }
        // `readFile` hands back a list, so this is a plain filter: the map keyed by remote file id is
        // built below, once, from the records that survived the file check.
        //
        // The check has to resolve the copy the same way the facade does - `storedName` inside the
        // downloads directory, not `localPath` - because a record written by this build carries no absolute
        // path at all (default ""), and testing that empty string dropped every saved file on the
        // next launch. That is what made cached pictures look undownloaded after a relaunch.
        val alive = loaded.filter { record ->
            fileExists(resolvedPath(record)) ||
                (record.localPath.isNotBlank() && fileExists(record.localPath))
        }
        val map = LinkedHashMap<String, DownloadRecord>(alive.size)
        alive.forEach { record -> map[record.remoteFileId] = record }
        memo = map
        if (alive.size != loaded.size) {
            // Rewrite once, so the next launch does not have to stat every record again.
            SafeLog.d(TAG, "dropped ${loaded.size - alive.size} download record(s) with no file")
            store(alive)
        }
        return map
    }

    fun record(record: DownloadRecord) = withLock {
        val current = LinkedHashMap(loadLocked())
        current[record.remoteFileId] = record
        memo = current
        store(current.values.toList())
    }

    fun forget(remoteFileIds: Collection<String>) = withLock {
        if (remoteFileIds.isEmpty()) return@withLock
        val current = LinkedHashMap(loadLocked())
        var changed = false
        remoteFileIds.forEach { id -> if (current.remove(id) != null) changed = true }
        if (!changed) return@withLock
        memo = current
        store(current.values.toList())
    }

    fun clear() = withLock {
        memo = HashMap()
        runCatching { removeFile(path()) }
            .onFailure { SafeLog.w(TAG, "could not clear the download history", it) }
        Unit
    }

    /** The record for [remoteFileId], or null when this device never saved it. */
    fun record(remoteFileId: String): DownloadRecord? = withLock { loadLocked()[remoteFileId] }

    private inline fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /**
     * Where a record's readable copy lives: `storedName` inside the downloads directory, else the
     * old absolute path. Names survive a container change, paths do not.
     */
    private fun resolvedPath(record: DownloadRecord): String {
        val name = record.storedName.ifEmpty { record.localPath.substringAfterLast('/') }
        return if (name.isNotBlank()) "${directories.downloads}/$name" else record.localPath
    }

    private fun store(records: List<DownloadRecord>) {
        runCatching {
            writeBytes(path(), json.encodeToString(DownloadHistoryFile(records = records)).encodeToByteArray())
        }.onFailure { SafeLog.w(TAG, "could not write the download history", it) }
    }

    private fun readFile(): List<DownloadRecord>? {
        val bytes = readBytes(path()) ?: return null
        return runCatching { json.decodeFromString<DownloadHistoryFile>(bytes.decodeToString()) }
            .getOrElse {
                SafeLog.w(TAG, "download history is unreadable; starting over")
                null
            }
            ?.takeIf { it.version == DOWNLOADS_VERSION }
            ?.records
    }

    private fun path(): String = directories.datastore + "/downloads.json"

    private companion object {
        const val TAG: String = "IosDownloadHistory"
    }
}
