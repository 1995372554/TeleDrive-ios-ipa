package com.drdisagree.teledrive.ios

/**
 * Callbacks the SwiftUI shell implements.
 *
 * This exists because `StateFlow` has no useful Objective-C representation: it would export as an
 * object Swift cannot subscribe to, and SwiftUI needs a concrete trigger to invalidate its views.
 * Every method is invoked on the main thread, in the order the state actually changed.
 *
 * The interface is deliberately narrow and made of the same flat snapshot types the rest of this
 * package exposes, so the shell never has to unwrap a generic or a sealed-class hierarchy.
 */
interface IosAppObserver {

    fun onAuthChanged(state: AuthSnapshot)

    fun onConnectionChanged(state: ConnectionSnapshot)

    fun onDrivesChanged(drives: List<DriveSnapshot>)

    fun onDownloadsChanged(downloads: List<DownloadSnapshot>)

    /**
     * One drive's file list, whenever it changes outside a [IosAppFacade.listFiles] call.
     *
     * Two cases need this: a file the user just uploaded has to appear in the list that is already
     * on screen, and a deleted one has to leave it. Both used to require closing and reopening the
     * app, because the list was only ever a snapshot of the last explicit fetch.
     *
     * [files] is the whole list for [chatId], not a delta, so the shell can replace its array
     * without merging. That keeps the newest-upload row at index 0, which is where the shell
     * scrolls to.
     */
    fun onFilesChanged(chatId: Long, files: List<FileSnapshot>)

    /**
     * Upload progress, one entry per transfer started through [IosAppFacade.uploadFile].
     *
     * Uploads used to be a single Boolean the shell flipped around one call, which could not say
     * which file was moving or how far it had got, and gave up entirely on failure. A list keyed by
     * a stable local id lets the shell show a bar per row and offer a retry for just the failed
     * one.
     */
    fun onUploadsChanged(uploads: List<UploadSnapshot>)
}
