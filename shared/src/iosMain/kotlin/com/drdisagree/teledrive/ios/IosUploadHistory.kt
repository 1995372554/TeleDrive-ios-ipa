package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One finished upload, kept after the transfer list forgets it.
 *
 * The live [UploadSnapshot] map is drained as soon as an upload lands: a row that stays forever
 * would make "uploads in progress" meaningless. But a failure needs to outlive the screen - the
 * user closes the panel, the app is relaunched, and the file that failed to send has to still be
 * there to retry. This is that memory, capped so it cannot grow without bound.
 */
@Serializable
data class UploadRecord(
    val localId: String,
    val chatId: Long,
    val fileName: String,
    /** Kept so a retry can re-send without asking for the asset again. */
    val localPath: String,
    val sizeBytes: Long,
    /** `COMPLETED`, `FAILED` or `CANCELLED`; the shell draws the difference. */
    val state: String,
    val message: String,
    val finishedAtSeconds: Long,
    val folderPath: String = "",
)

@Serializable
private data class UploadHistoryFile(
    val version: Int = UPLOAD_HISTORY_VERSION,
    val records: List<UploadRecord> = emptyList(),
)

/** Top-level because [UploadHistoryFile] is: a class cannot see its own companion from outside. */
private const val UPLOAD_HISTORY_VERSION: Int = 1

internal class IosUploadHistory(private val directories: IosStorageDirectories) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private var memo: MutableList<UploadRecord>? = null

    /** Newest first, which is the order a history screen wants. */
    fun load(): List<UploadRecord> {
        memo?.let { return it.toList() }
        val bytes = readBytes(path()) ?: return emptyList<UploadRecord>().also { memo = mutableListOf() }
        val records = runCatching { json.decodeFromString<UploadHistoryFile>(bytes.decodeToString()) }
            .getOrElse {
                SafeLog.w(TAG, "upload history is unreadable; starting over")
                null
            }
            ?.takeIf { it.version == UPLOAD_HISTORY_VERSION }
            ?.records
            .orEmpty()
        memo = records.toMutableList()
        return records
    }

    /**
     * Adds [record], replacing an earlier entry for the same local id.
     *
     * A retry keeps the local id - the shell re-sends the same row - so replacing rather than
     * appending is what keeps one file from leaving a trail of failures behind it. Once it finally
     * succeeds the replacement reads `COMPLETED`, which is the honest state of that file.
     */
    fun put(record: UploadRecord) {
        val current = load().toMutableList()
        current.removeAll { it.localId == record.localId }
        current.add(0, record)
        val trimmed = current.take(MAX_RECORDS)
        memo = trimmed.toMutableList()
        runCatching {
            writeBytes(path(), json.encodeToString(UploadHistoryFile(records = trimmed)).encodeToByteArray())
        }.onFailure { SafeLog.w(TAG, "could not write the upload history", it) }
    }

    fun remove(localId: String) {
        val current = load().toMutableList()
        if (!current.removeAll { it.localId == localId }) return
        memo = current
        runCatching {
            writeBytes(path(), json.encodeToString(UploadHistoryFile(records = current)).encodeToByteArray())
        }.onFailure { SafeLog.w(TAG, "could not write the upload history", it) }
    }

    fun clear() {
        memo = mutableListOf()
        runCatching { removeFile(path()) }
            .onFailure { SafeLog.w(TAG, "could not clear the upload history", it) }
    }

    private fun path(): String = directories.datastore + "/uploads.json"

    private companion object {
        const val TAG: String = "IosUploadHistory"

        /** Enough to find the send that failed; not so many that the file becomes a database. */
        const val MAX_RECORDS: Int = 100
    }
}
