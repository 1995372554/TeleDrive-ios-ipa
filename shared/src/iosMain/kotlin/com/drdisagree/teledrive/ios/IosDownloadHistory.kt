package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
    val localPath: String,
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

    fun load(): Map<String, DownloadRecord> {
        memo?.let { return it }
        val loaded = readFile() ?: return HashMap<String, DownloadRecord>().also { memo = it }
        val alive = loaded.filterValues { fileExists(it.localPath) }
        val map = LinkedHashMap<String, DownloadRecord>(alive)
        memo = map
        if (alive.size != loaded.size) {
            // Rewrite once, so the next launch does not have to stat every record again.
            SafeLog.d(TAG, "dropped ${loaded.size - alive.size} download record(s) with no file")
            store(alive.values.toList())
        }
        return map
    }

    fun record(record: DownloadRecord) {
        val current = LinkedHashMap(load())
        current[record.remoteFileId] = record
        memo = current
        store(current.values.toList())
    }

    fun forget(remoteFileIds: Collection<String>) {
        if (remoteFileIds.isEmpty()) return
        val current = LinkedHashMap(load())
        var changed = false
        remoteFileIds.forEach { id -> if (current.remove(id) != null) changed = true }
        if (!changed) return
        memo = current
        store(current.values.toList())
    }

    fun clear() {
        memo = HashMap()
        runCatching { removeFile(path()) }
            .onFailure { SafeLog.w(TAG, "could not clear the download history", it) }
    }

    /** The record for [remoteFileId], or null when this device never saved it. */
    fun record(remoteFileId: String): DownloadRecord? = load()[remoteFileId]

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
        const val DOWNLOADS_VERSION: Int = 1
    }
}
