package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.posix.time

/**
 * The on-disk cache the shell reads before it asks Telegram anything.
 *
 * Two separate problems are solved here, and they have different lifetimes:
 *
 * - **A drive's file list** is expensive to rebuild because every page is a server-side search.
 *   Caching the first page means the list is on screen the instant the row is tapped, and the
 *   network answer only has to add what is genuinely new.
 * - **The file counts shown next to each drive** cost three searches per drive (documents,
 *   photos+videos, animations). Recomputing all of them on every launch is what made the drive
 *   list sit blank for seconds before appearing, so the counts are cached alongside a timestamp
 *   and only recounted when the caller asks for a forced refresh.
 *
 * Both caches are keyed the way the shell thinks: files by `chatId`, counts by `chatId`. The
 * newest message id stored with a page is the increment check - when a fresh first page reports
 * the same newest id, nothing changed and the cached page is already correct.
 *
 * Everything is plain text JSON under `datastore/cache`, written through a temporary file so an
 * interrupted write cannot leave a half file behind. A cache that cannot be read is treated as
 * absent rather than as an error: the caller falls back to the network, which is the state that
 * has always worked.
 */
internal class IosDriveCache(private val directories: IosStorageDirectories) {

    @Serializable
    internal data class CachedFile(
        val messageId: Long,
        val remoteFileId: String,
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val caption: String,
        val dateSeconds: Int,
        val mediaKind: String,
        /**
         * Whether this file's payload is an encrypted container.
         *
         * Defaulted so a page written by a build that had no field here still decodes: a missing
         * optional is "not encrypted", and the alternative - dropping the whole cached page -
         * would cost a search on the very launch that upgraded.
         */
        val encrypted: Boolean = false,
        /**
         * The manifest's folder, so the cached page can draw its groups before the network answers.
         *
         * Defaulted for the same reason as [encrypted]: a page written by an older build decodes as
         * "drive root" instead of being dropped, and the next fetch corrects it.
         */
        val folderPath: String = "",
    )

    /**
     * One drive's first page.
     *
     * [complete] records whether that page reached the end of the chat. Without it the shell
     * cannot tell "this drive holds 12 files" from "this drive holds at least 12 files", and it
     * would stop paging a drive that has more.
     */
    @Serializable
    internal data class CachedPage(
        val version: Int = CACHE_VERSION,
        val chatId: Long,
        val newestMessageId: Long,
        val oldestMessageId: Long,
        val complete: Boolean,
        val cachedAtSeconds: Long,
        val files: List<CachedFile>,
    )

    /**
     * One drive as the list screen needs it.
     *
     * Titles and counts live here rather than only in the shell's `drives.json`, because that file
     * holds ids alone. Without a cached copy every launch has to re-scan the account before it can
     * draw a single row, which is the blank gap the user described.
     */
    @Serializable
    internal data class CachedDrive(
        val chatId: Long,
        val title: String,
        val documentCount: Int,
        val photoPath: String,
        /** When this drive's count was last measured by a real search, not when it was last seen. */
        val countedAtSeconds: Long,
    )

    @Serializable
    internal data class CachedDrives(
        val version: Int = CACHE_VERSION,
        val drives: List<CachedDrive>,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ---- drive list -----------------------------------------------------------------------

    /**
     * The drives discovered by an earlier launch, newest count first.
     *
     * Read before any network call so the list renders from disk, then replaced by whatever the
     * refresh actually finds. Returning an empty list for a readable-but-stale file would be worse
     * than the network round trip it saves, hence no staleness cutoff here: the caller decides how
     * long a count may be trusted, because only it knows whether the user asked for a refresh.
     */
    fun loadDrives(): List<CachedDrive> {
        val bytes = readBytes(drivesPath()) ?: return emptyList()
        return runCatching { json.decodeFromString<CachedDrives>(bytes.decodeToString()) }
            .getOrElse {
                SafeLog.w(TAG, "cached drive list is unreadable; scanning instead")
                null
            }
            ?.takeIf { it.version == CACHE_VERSION }
            ?.drives
            ?: emptyList()
    }

    /**
     * Merges freshly discovered drives into the cache.
     *
     * Merged rather than replaced on purpose. A refresh that failed halfway, or one that ran
     * before Telegram finished indexing a channel, returns fewer drives than are really there; a
     * wholesale write would then delete real drives from the cache and they would not reappear
     * until the next launch that happened to succeed. Everything absent is kept, and a drive whose
     * count the caller did not re-measure keeps its previous timestamp so it still ages out
     * normally.
     *
     * @param counted the chat ids whose [CachedDrive.documentCount] in [drives] is a fresh
     * measurement; ids outside it keep their stored count and timestamp.
     */
    fun mergeDrives(drives: List<CachedDrive>, counted: Set<Long>) {
        if (drives.isEmpty()) return
        runCatching {
            val now = nowSeconds()
            val previous = loadDrives().associateBy { it.chatId }
            val merged = LinkedHashMap<Long, CachedDrive>(previous)
            for (drive in drives) {
                val before = previous[drive.chatId]
                val fresh = drive.chatId in counted
                merged[drive.chatId] = drive.copy(
                    // A title always comes from the newest answer: a rename must stick.
                    title = drive.title.ifEmpty { before?.title.orEmpty() },
                    documentCount = if (fresh) drive.documentCount else before?.documentCount ?: drive.documentCount,
                    photoPath = drive.photoPath.ifEmpty { before?.photoPath.orEmpty() },
                    countedAtSeconds = if (fresh) now else before?.countedAtSeconds ?: now,
                )
            }
            val payload = CachedDrives(drives = merged.values.toList())
            writeBytes(drivesPath(), json.encodeToString(payload).encodeToByteArray())
            SafeLog.d(TAG, "cached ${merged.size} drives (${counted.size} recounted)")
        }.onFailure { SafeLog.w(TAG, "could not cache drive list", it) }
    }

    fun dropDrive(chatId: Long) {
        runCatching {
            val kept = loadDrives().filterNot { it.chatId == chatId }
            writeBytes(
                drivesPath(),
                json.encodeToString(CachedDrives(drives = kept)).encodeToByteArray(),
            )
            removeFile(pagePath(chatId))
        }.onFailure { SafeLog.w(TAG, "could not drop drive $chatId from cache", it) }
    }

    /** Forgets every cached drive and count, so the next discovery is a real scan again. */
    fun clearDrives() {
        runCatching { removeFile(drivesPath()) }
            .onFailure { SafeLog.w(TAG, "could not clear the cached drive list", it) }
    }

    /** True when [drive]'s count is older than [maxAgeSeconds], so the caller must recount it. */
    fun isCountStale(drive: CachedDrive, now: Long, maxAgeSeconds: Long): Boolean =
        now - drive.countedAtSeconds > maxAgeSeconds

    // ---- file pages -----------------------------------------------------------------------

    /**
     * The cached first page for [chatId], or null when there is none.
     *
     * A page written by an older build is dropped, not migrated: the two caches are derived data
     * and rebuilding one costs a single search, which is cheaper than carrying a migration for
     * every field ever added.
     */
    fun loadPage(chatId: Long): CachedPage? {
        val bytes = readBytes(pagePath(chatId)) ?: return null
        return runCatching { json.decodeFromString<CachedPage>(bytes.decodeToString()) }
            .getOrElse {
                SafeLog.w(TAG, "cached page for $chatId is unreadable; ignoring")
                null
            }
            ?.takeIf { it.version == CACHE_VERSION && it.chatId == chatId }
    }

    /**
     * Stores the first page for [chatId].
     *
     * Only ever called with the page that starts at message id 0: deeper pages are a scrolling
     * detail, and caching them would mean either a second file per drive or rewriting one file
     * on every scroll, both of which cost more than the search they save.
     *
     * A page with no files still gets written. "This drive is empty" is an answer worth caching -
     * otherwise every visit repeats the retry loop that waits for a channel to finish indexing.
     */
    fun storePage(chatId: Long, page: CachedPage) {
        runCatching {
            writeBytes(pagePath(chatId), json.encodeToString(page).encodeToByteArray())
            SafeLog.d(TAG, "cached ${page.files.size} files for $chatId")
        }.onFailure { SafeLog.w(TAG, "could not cache page for $chatId", it) }
    }

    /**
     * Records that a fetch confirmed the cached page is still current.
     *
     * Called when a fresh first page carries the same newest message id as the cache. Rewriting
     * the file keeps the age honest, which is what stops the next launch from re-fetching to
     * check again.
     */
    fun touchPage(chatId: Long, cached: CachedPage) {
        storePage(chatId, cached.copy(cachedAtSeconds = nowSeconds()))
    }

    fun dropPage(chatId: Long) {
        runCatching { removeFile(pagePath(chatId)) }
            .onFailure { SafeLog.w(TAG, "could not drop cached page for $chatId", it) }
    }

    /**
     * Removes [removed] from a cached first page after the user deleted those files.
     *
     * Without this the row comes straight back on the next launch: the page is read from disk
     * before the network answers, so a deleted file would be drawn again from a cache that still
     * lists it, and the user would be told the delete did not work.
     *
     * The page keeps its `newestMessageId` unless the newest file itself was the one deleted, in
     * which case the id moves down to the surviving head. Leaving a deleted id as the increment
     * marker would make every later refresh look like "nothing new" while the real head has moved.
     */
    fun forgetFiles(chatId: Long, removed: Set<Long>) {
        if (removed.isEmpty()) return
        runCatching {
            val page = loadPage(chatId) ?: return
            val kept = page.files.filterNot { it.messageId in removed }
            if (kept.size == page.files.size) return
            val newest = kept.maxOfOrNull { it.messageId } ?: 0L
            val oldest = kept.minOfOrNull { it.messageId } ?: 0L
            storePage(
                chatId,
                page.copy(
                    newestMessageId = if (page.newestMessageId in removed) newest else page.newestMessageId,
                    oldestMessageId = if (page.oldestMessageId in removed) oldest else page.oldestMessageId,
                    files = kept,
                ),
            )
        }.onFailure { SafeLog.w(TAG, "could not drop deleted files from the cache for $chatId", it) }
    }

    // ---- plumbing -------------------------------------------------------------------------

    /**
     * Rewrites cached rows in place after their name, folder or trash stamp changed here.
     *
     * The caption is the source of truth and every one of those changes edits it, so the cache has
     * to follow: it is read before the network answers, and a row that still says "Photos/2024"
     * would draw the file in the folder the user just moved it out of until something else forced
     * a refetch. The head id is deliberately untouched - nothing was added or deleted, so the
     * "same head, keep the page" check stays valid.
     */
    fun patchFiles(chatId: Long, patched: Map<Long, CachedFile>) {
        if (patched.isEmpty()) return
        runCatching {
            val page = loadPage(chatId) ?: return
            var changed = false
            val next = page.files.map { file ->
                val replacement = patched[file.messageId]
                if (replacement == null) {
                    file
                } else {
                    changed = true
                    replacement
                }
            }
            if (!changed) return
            storePage(chatId, page.copy(files = next))
        }.onFailure { SafeLog.w(TAG, "could not patch the cache for $chatId", it) }
    }

    private fun drivesPath(): String = directory() + "/drives.json"

    private fun pagePath(chatId: Long): String = directory() + "/files-$chatId.json"

    private fun directory(): String = directories.driveCache

    private fun nowSeconds(): Long = currentTimeSeconds()

    private companion object {
        const val TAG: String = "IosDriveCache"

        /**
         * Bumped whenever the shape below changes. A mismatch drops the file instead of failing
         * to parse it, because both caches are cheap to rebuild from one search each.
         */
        const val CACHE_VERSION: Int = 1
    }
}

/** Wall clock in whole seconds; the caches only ever need "how old is this". */
@OptIn(ExperimentalForeignApi::class)
internal fun currentTimeSeconds(): Long = time(null)
