package com.drdisagree.teledrive.core.files

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

/**
 * The app's directory layout, resolved once at startup.
 *
 * The JVM layer addresses files through `java.io.File`; this type exists so the iOS layer never
 * has to. Plain strings rather than okio: the only thing the engine needs is an absolute path to
 * hand to TDLib and to the Keychain-adjacent stores, and keeping the type as `String` means this
 * file has no dependency to resolve on any host.
 *
 * Everything below [root] is created up front, because iOS reports a missing container
 * subdirectory as a write failure rather than creating it on demand.
 */
class IosStorageDirectories(
    /**
     * `NSDocumentDirectory`: user-visible content. In this container it is replaced together
     * with the app on an install, while the library below outlives one.
     */
    val documents: String,
    /** `NSLibraryDirectory`: app state, database and the TDLib working set. */
    val library: String,
    /** `NSCachesDirectory`: safe for the system to reclaim under storage pressure. */
    val caches: String
) {

    /** Passed to TdJsonTelegramClient, which appends `tdlib-db` and `tdlib-files` itself. */
    val root: String = join(library, "TeleDrive")

    val databases: String = join(root, "databases")
    val tdlibDatabase: String = join(root, "tdlib-db")
    val tdlibFiles: String = join(root, "tdlib-files")

    /**
     * Thumbnails this app made itself.
     *
     * Under `root` rather than `caches`: the gallery and the file list read these on every screen,
     * and "the picture shows once, then the cache is gone after a relaunch" is exactly what a
     * directory the system can empty at will looks like. They are tens of kilobytes each, so
     * keeping them out of the reclaimable cache costs little.
     */
    val thumbnails: String = join(root, "thumbnails")

    /** Where earlier builds kept them; copied into [thumbnails] once on launch. */
    val legacyThumbnails: String = join(caches, "thumbnails")

    val debugLogs: String = join(root, "logs")
    val datastore: String = join(root, "datastore")

    /**
     * Sealed copies of the per-purpose keys, one file each.
     *
     * Under `root` rather than `caches`: losing these to a storage-pressure reclaim would make
     * every file already encrypted under them unreadable, and the content key cannot be minted
     * again without orphaning that data.
     */
    val keys: String = join(root, "keys")

    /**
     * Where the shell's own listings are cached.
     *
     * Under `datastore` rather than `caches` on purpose: the system empties `caches` whenever it
     * wants room, and a drive list that silently disappears after the app has been in the
     * background for a day is exactly the blank-screen complaint this cache exists to fix.
     */
    val driveCache: String = join(datastore, "cache")

    /**
     * Where the readable copies of downloaded files live.
     *
     * Under [root] rather than `documents`: the on-device log showed the download history
     * surviving a rebuild while every file it named was gone — this container's Documents folder
     * is replaced along with the app, the library is not. A copy that vanishes on the next
     * install is worth nothing, so the copies sit next to the keys and the cache, which do
     * persist. Files saved by earlier builds are moved over once in [IosAppFacade.start].
     */
    val downloads: String = join(root, "downloads")

    /** Where builds up to this one saved downloads; moved into [downloads] once on launch. */
    val legacyDownloads: String = join(documents, "TeleDrive")

    /** Every directory the app expects to exist, in creation order. */
    fun all(): List<String> = listOf(
        root, databases, tdlibDatabase, tdlibFiles, thumbnails, debugLogs, datastore, driveCache,
        keys, downloads
    )

    private fun join(base: String, child: String): String =
        if (base.endsWith("/")) base + child else "$base/$child"

    companion object {
        /**
         * Resolves the three container roots the Swift host passes in.
         *
         * The paths arrive as plain strings from `NSSearchPathForDirectoriesInDomains` rather than
         * being looked up here, so this class stays free of Foundation bindings and can be
         * exercised anywhere.
         */
        fun fromContainerPaths(
            documentsPath: String,
            libraryPath: String,
            cachesPath: String
        ): IosStorageDirectories = IosStorageDirectories(
            documents = documentsPath.trimEnd('/'),
            library = libraryPath.trimEnd('/'),
            caches = cachesPath.trimEnd('/')
        )
    }
}

/**
 * Creates every directory, tolerating one that already exists.
 *
 * Takes the creation primitive as a parameter instead of calling a filesystem directly, so the
 * caller decides which dispatcher and which API handle the work.
 */
suspend fun IosStorageDirectories.ensureCreated(createDirectory: suspend (String) -> Unit) {
    for (directory in all()) {
        createDirectory(directory)
    }
}

/**
 * The single place that decides which dispatcher filesystem work runs on.
 *
 * Kept as a named property instead of scattered `Dispatchers.IO` references so the iOS build has
 * exactly one switch to flip if the Apple implementation needs a different queue.
 */
internal val ioDispatcher get() = Dispatchers.IO
