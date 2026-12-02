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
}
