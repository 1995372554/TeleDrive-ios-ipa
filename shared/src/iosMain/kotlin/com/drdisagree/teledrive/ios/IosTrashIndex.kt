package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * When this device moved a message to the trash.
 *
 * Trash is a manifest field upstream (`"tr": trashedAt`) and this build writes it there too, so a
 * file trashed here reads as trashed on Android and the other way round. The index exists for the
 * two cases the caption cannot answer on its own: a row whose caption was written by a build that
 * predates manifests, and a cached page served before the channel is read again. Both are answered
 * in one place instead of being re-derived in every list.
 */
@Serializable
internal data class TrashRecord(
    val messageId: Long,
    val remoteFileId: String,
    val trashedAt: Long,
    /** The folder the file was in, so a restore puts it back instead of dropping it at the root. */
    val folderPath: String = "",
    val fileName: String = "",
)

@Serializable
private data class TrashFile(
    val version: Int = TRASH_VERSION,
    val records: List<TrashRecord> = emptyList(),
)

/**
 * Bumped when the record shape changes. A file written by a newer build is ignored rather than
 * half-decoded, which is the only safe reading of a format this small.
 */
private const val TRASH_VERSION: Int = 1

internal class IosTrashIndex(private val directories: IosStorageDirectories) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()
    private val path: String get() = "${directories.datastore}/trash.json"

    fun load(): Map<Long, TrashRecord> = runCatching { read() }
        .onFailure { SafeLog.w(TAG, "trash index unreadable", it) }
        .getOrDefault(emptyMap())

    fun stampOf(messageId: Long): Long? = load()[messageId]?.trashedAt

    suspend fun move(records: List<TrashRecord>) {
        if (records.isEmpty()) return
        mutex.withLock {
            val current = read().toMutableMap()
            records.forEach { current[it.messageId] = it }
            write(current.values.toList())
        }
    }

    /** Drops the stamps: the files are live again, and their captions say so on their own. */
    suspend fun restore(messageIds: List<Long>) {
        if (messageIds.isEmpty()) return
        mutex.withLock {
            val current = read().toMutableMap()
            messageIds.forEach { current.remove(it) }
            write(current.values.toList())
        }
    }

    /** Same effect as [restore] for this file, named for the caller that deletes for good. */
    suspend fun forget(messageIds: List<Long>) = restore(messageIds)

    private fun read(): Map<Long, TrashRecord> {
        val bytes = readBytes(path) ?: return emptyMap()
        val payload = bytes.decodeToString()
        if (payload.isBlank()) return emptyMap()
        val file = json.decodeFromString(TrashFile.serializer(), payload)
        if (file.version > TRASH_VERSION) return emptyMap()
        return file.records.associateBy { it.messageId }
    }

    private fun write(records: List<TrashRecord>) {
        val payload = json.encodeToString(
            TrashFile.serializer(),
            TrashFile(records = records.sortedByDescending { it.trashedAt }),
        )
        writeBytes(path, payload.encodeToByteArray())
    }

    private companion object {
        const val TAG = "IosTrashIndex"
    }
}
