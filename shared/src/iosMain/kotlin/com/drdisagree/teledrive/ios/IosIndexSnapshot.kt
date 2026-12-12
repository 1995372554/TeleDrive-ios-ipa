package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.crypto.Sha256
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.TelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramDownloadEvent
import com.drdisagree.teledrive.core.telegram.TelegramUploadEvent
import com.drdisagree.teledrive.data.remote.telegram.IndexSnapshotEntry
import com.drdisagree.teledrive.data.remote.telegram.IndexSnapshotFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSLock
import kotlin.concurrent.Volatile

/**
 * The drive index: one small file per channel that lists everything in it.
 *
 * Telegram has no "enumerate this channel" call. Every screenful of a drive is a separate search,
 * so a channel of thousands of files costs thousands of round trips before the list is whole. The
 * JVM build solves that by uploading a gzipped snapshot of the entire drive and reading that one
 * message instead of paging; this is the same mechanism for iOS.
 *
 * The format is not this file's invention: [IndexSnapshotFile] and [IndexSnapshotEntry] live in
 * commonMain and are exactly what the Android build reads and writes. A drive indexed on Android
 * therefore opens here in one request, and an index written here is readable there - which is also
 * why the payload is real gzip rather than a private encoding.
 *
 * Where the pointer lives: the JVM build keeps `indexMessageId` inside `teledrive.folders.json`.
 * iOS has no such file - its groups are derived from the manifests' `folderPath` - so the pointer
 * is kept in [PointerStore], keyed by chat id. An index is also findable without the pointer, since
 * it is uploaded after the files it describes and so is the newest message in the channel; that is
 * what makes a fresh install work.
 *
 * Nothing here is required for correctness. A missing, unreadable or stale index only means the
 * list pages exactly as it did before, so every failure path returns null instead of throwing.
 */
internal class IosIndexSnapshot(
    private val directories: IosStorageDirectories,
    private val client: TelegramClient,
    /**
     * The facade's own "this message is bookkeeping, not a file" rule.
     *
     * Injected rather than reimplemented: the index is written here but the definition of what a
     * drive row is belongs to the facade, and two copies of that list would drift the moment one of
     * them learned about a new bookkeeping file. Entries that slipped through would be rendered as
     * files by the very list this index exists to speed up.
     */
    private val isInternal: (RemoteDocument) -> Boolean,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val pointers = PointerStore(directories)

    /**
     * What this launch has seen of each drive.
     *
     * The caller hands over raw documents one page at a time and keeps only snapshots, but writing
     * an index needs every document in the channel. So the accumulation lives here. [lock] because
     * a pull-to-refresh and a scroll can be fetching two pages of the same drive at once, and a
     * lost page means a written index that omits files.
     */
    private val lock = NSLock()
    private val scanned = mutableMapOf<Long, MutableList<RemoteDocument>>()

    /**
     * The index messages seen this launch, newest first.
     *
     * Kept separately from [scanned] because an index is not a file and must never enter the
     * entries, but rewriting one has to delete the one it replaces. Recording them as pages arrive
     * is what lets that happen even when the user scrolled all the way to the bottom, at which
     * point the index - uploaded last - is many pages above and no longer in hand.
     */
    private val snapshots = mutableMapOf<Long, MutableList<RemoteDocument>>()

    /**
     * Runs [block] under [lock].
     *
     * `NSLock` rather than `@Synchronized`: Kotlin/Native's monitor and Foundation's lock are two
     * different primitives, and every other lock in this file's callers is an `NSLock`, so keeping
     * one kind means a thread that blocks here is visibly waiting on the same thing.
     */
    private inline fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** True for the index message itself, whichever build uploaded it. */
    fun isSnapshot(document: RemoteDocument): Boolean =
        document.fileName == IndexSnapshotFile.FILE_NAME &&
            document.caption.startsWith(IndexSnapshotFile.MARKER)

    /**
     * The whole drive as documents, or null when this drive has no index that can be read.
     *
     * Callers use this only when they have nothing cached: an index is a listing taken at some
     * moment, and taking it over a newer local cache would bring back files the user has since
     * deleted.
     */
    suspend fun load(chatId: Long): List<RemoteDocument>? {
        val document = locate(chatId) ?: return null
        // Filtered on the way out, not only on the way in: an index written by a build that
        // recorded a bookkeeping file would otherwise hand the list a row for a passphrase blob.
        // The JVM build's `applySnapshot` does the same, and for the same reason.
        return readEntries(document)?.filterNot(isInternal)
    }

    /**
     * Adds one fetched page to what this launch knows about [chatId].
     *
     * The caller passes the raw page, index messages and all: those are split out here so that a
     * page holding an index is still recorded even though it is not a file.
     */
    fun note(chatId: Long, documents: List<RemoteDocument>) {
        if (documents.isEmpty()) return
        withLock {
            val files = scanned.getOrPut(chatId) { mutableListOf() }
            val found = snapshots.getOrPut(chatId) { mutableListOf() }
            // Deduplicated by message id: pages overlap when a new file arrives mid-scroll, and the
            // index is keyed by message id, so a repeat would also change the fingerprint and
            // cause a pointless rewrite.
            val knownFiles = files.mapTo(mutableSetOf()) { it.messageId }
            val knownSnapshots = found.mapTo(mutableSetOf()) { it.messageId }
            documents.forEach { document ->
                if (isSnapshot(document)) {
                    if (knownSnapshots.add(document.messageId)) found += document
                } else if (!isInternal(document) && knownFiles.add(document.messageId)) {
                    files += document
                }
            }
        }
    }

    /**
     * Writes an index when this launch has seen the end of a drive.
     *
     * Called once the cursor runs out, which is the only moment the accumulated pages are known to
     * be the whole channel. Both thresholds below come from the JVM build: a drive under [MIN_ENTRIES]
     * does not need an index, and one younger than a day is not rewritten even when it changed, so
     * two clients on one channel do not race each other uploading near-duplicates.
     *
     * After that day the fingerprint decides, and it is computed with the same recipe the JVM build
     * uses - see [fingerprintOf] - so both ends agree on whether the index is current.
     */
    suspend fun refreshIfComplete(chatId: Long): RemoteDocument? {
        val documents = withLock { scanned[chatId]?.toList() }.orEmpty()
        if (documents.size < MIN_ENTRIES) return null
        val known = withLock { snapshots[chatId]?.toList() }.orEmpty()
        val newest = locate(chatId)
        if (newest != null) {
            val ageSeconds = currentTimeSeconds() - newest.dateSeconds
            if (ageSeconds < REFRESH_SECONDS) return null
            val sameContent = newest.caption.endsWith(fingerprintOf(documents))
            if (sameContent && pointers.get(chatId) == newest.messageId) return null
        }
        return runCatching { write(chatId, documents, known) }
            .onFailure { SafeLog.w(TAG, "could not write the drive index", it) }
            .getOrNull()
    }

    /**
     * Finds the index message: what this launch already saw, then the remembered pointer.
     *
     * Memory first because it costs nothing and is, by construction, a page the caller just
     * received. The pointer is the fallback for a fresh launch whose first page no longer holds the
     * index - a drive that has grown past a page since it was indexed - and one `getDocument` is
     * still far cheaper than a page of search.
     */
    private suspend fun locate(chatId: Long): RemoteDocument? {
        val remembered = withLock {
            snapshots[chatId]?.maxByOrNull { it.messageId }
        }
        if (remembered != null) return remembered
        val pointed = pointers.get(chatId)?.let { messageId ->
            runCatching { client.getDocument(chatId, messageId) }.getOrNull()
                ?.takeIf(::isSnapshot)
        }
        if (pointed != null) {
            recordSnapshot(chatId, pointed)
            return pointed
        }
        return null
    }

    private fun recordSnapshot(chatId: Long, document: RemoteDocument) = withLock {
        val found = snapshots.getOrPut(chatId) { mutableListOf() }
        if (found.none { it.messageId == document.messageId }) found += document
    }

    /**
     * Downloads and decodes an index message, or null when it cannot be trusted.
     *
     * The version and the channel are both checked. A file copied into the wrong channel, or one
     * written by a build that changed the entry shape, decodes into rows pointing at messages that
     * are not there; returning null falls back to paging, which always works.
     */
    private suspend fun readEntries(document: RemoteDocument): List<RemoteDocument>? =
        runCatching {
            var localPath: String? = null
            client.downloadDocument(document.remoteFileId).collect { event ->
                if (event is TelegramDownloadEvent.Completed) localPath = event.localPath
            }
            val path = localPath ?: return@runCatching null
            // Inflated straight from the file: a drive of a few thousand entries gzips to well
            // under a megabyte but inflates past what `readBytes` will hold, and the gzip reader
            // never has the whole container in hand either way.
            val plain = IosGzip.readFrom(path) ?: return@runCatching null
            val parsed = json.decodeFromString<IndexSnapshotFile>(plain.decodeToString())
            if (parsed.version != IndexSnapshotFile.VERSION) return@runCatching null
            if (parsed.chatId != document.chatId) return@runCatching null
            parsed.entries.map { it.toDocument(document.chatId) }
        }
            .onFailure { SafeLog.w(TAG, "the drive index could not be read; falling back to paging", it) }
            .getOrNull()

    private suspend fun write(
        chatId: Long,
        documents: List<RemoteDocument>,
        replaceable: List<RemoteDocument>,
    ): RemoteDocument? {
        val payload = IndexSnapshotFile(
            chatId = chatId,
            entries = documents.sortedBy { it.messageId }.map { IndexSnapshotEntry.of(it) },
        )
        val gzipped = json.encodeToString(payload).encodeToByteArray()
        val staging = directories.datastore + "/staging"
        makeDirectory(staging)
        val path = "$staging/${IndexSnapshotFile.FILE_NAME}"
        try {
            if (!IosGzip.writeTo(path, gzipped)) {
                SafeLog.w(TAG, "could not gzip the drive index; leaving the old one in place")
                return null
            }
            var written: RemoteDocument? = null
            client.uploadDocument(
                chatId = chatId,
                localPath = path,
                fileName = IndexSnapshotFile.FILE_NAME,
                mimeType = "application/gzip",
                caption = "${IndexSnapshotFile.MARKER} ${fingerprintOf(documents)}",
            ).collect { event ->
                if (event is TelegramUploadEvent.Completed) written = event.document
            }
            val document = written ?: return null
            pointers.put(chatId, document.messageId)
            recordSnapshot(chatId, document)
            // Old indexes go only after the new one is safely in the channel: deleting first would
            // leave a drive with no index at all if the upload failed.
            val stale = replaceable.map { it.messageId }.filter { it != document.messageId }
            if (stale.isNotEmpty()) {
                runCatching { client.deleteMessages(chatId, stale) }
                    .onFailure { SafeLog.w(TAG, "could not remove $stale stale index message(s)", it) }
                withLock {
                    snapshots[chatId]?.removeAll { it.messageId in stale }
                }
            }
            return document
        } finally {
            removeFile(path)
        }
    }

    /**
     * A short hash of everything in the drive, used to notice that nothing changed.
     *
     * Byte for byte the same input as the JVM build: one line per document holding the message id,
     * the unique file id and the caption, each terminated by a newline. That matters because the
     * other clients compare their own fingerprint against the one stored in the caption - if the
     * two computed different strings from the same drive, each build would judge the index stale
     * and rewrite it, and a channel used from both ends would collect a new index on every refresh.
     */
    private fun fingerprintOf(documents: List<RemoteDocument>): String {
        val canonical = documents
            .sortedBy { it.messageId }
            .joinToString(separator = "") { "${it.messageId}|${it.uniqueFileId}|${it.caption}\n" }
        val digest = Sha256.digest(canonical.encodeToByteArray())
        return digest.take(FINGERPRINT_BYTES).joinToString("") { byte ->
            HEX[(byte.toInt() shr 4) and 0x0F].toString() + HEX[byte.toInt() and 0x0F]
        }
    }

    /**
     * Remembers which message holds each channel's index.
     *
     * A separate file rather than a field on `IosSettings` because it changes on every index
     * rewrite: keeping it out of `settings.json` means a refresh does not rewrite the user's
     * switches, and a corrupted pointer costs only the cheaper of the two lookups.
     */
    private class PointerStore(private val directories: IosStorageDirectories) {

        @Serializable
        private data class Payload(
            val version: Int = VERSION,
            val pointers: Map<String, Long> = emptyMap(),
        )

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        @Volatile
        private var cached: Payload? = null

        fun get(chatId: Long): Long? = read().pointers[chatId.toString()]?.takeIf { it > 0L }

        fun put(chatId: Long, messageId: Long) {
            val next = read().pointers + (chatId.toString() to messageId)
            write(Payload(pointers = next))
        }

        private fun read(): Payload {
            cached?.let { return it }
            val bytes = readBytes(path()) ?: return Payload().also { cached = it }
            val parsed = runCatching { json.decodeFromString<Payload>(bytes.decodeToString()) }
                .getOrElse {
                    SafeLog.w(TAG, "index pointers unreadable; forgetting them")
                    Payload()
                }
                .takeIf { it.version == VERSION }
                ?: Payload()
            cached = parsed
            return parsed
        }

        private fun write(next: Payload) {
            cached = next
            runCatching {
                makeDirectory(directories.datastore)
                writeBytes(path(), json.encodeToString(next).encodeToByteArray())
            }.onFailure { SafeLog.w(TAG, "could not save index pointers", it) }
        }

        private fun path(): String = directories.datastore + "/index.json"

        private companion object {
            const val VERSION = 1
        }
    }

    private companion object {
        const val TAG = "IosIndexSnapshot"

        /** Below this there is nothing to save: paging a small drive is a handful of requests. */
        const val MIN_ENTRIES = 100

        /** An index younger than a day is reused without even hashing the drive. */
        const val REFRESH_SECONDS = 24 * 60 * 60

        /** Enough bytes to notice a change, short enough to sit in a caption. */
        const val FINGERPRINT_BYTES = 8

        const val HEX = "0123456789abcdef"
    }
}
