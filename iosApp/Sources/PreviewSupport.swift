import AVKit
import QuickLook
import SwiftUI
import UIKit

/// A system preview for a file already on disk.
///
/// The app draws its own preview for photos, because a photo is the common case and a custom view
/// keeps the sheet's layout; everything else - video, PDF, a document from the Files app - would
/// need a player or renderer the app does not have. Quick Look already has all of them, and it is
/// the same viewer the Files app opens, so a file previewed here behaves like the same file
/// previewed there.
///
/// It takes a URL rather than a `FileSnapshot` because that is all it needs: by the time this is
/// shown, the download has finished and its bytes - decrypted, when the file was sealed - are at
/// that path.
struct QuickLookPreview: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        // The controller asks its data source for one item per row; without this the sheet opens
        // on an empty "No Preview" page, which reads as a broken file rather than a missing wire.
        controller.dataSource = context.coordinator
        return controller
    }

    func updateUIViewController(_ controller: QLPreviewController, context: Context) {
        // Nothing to update: a preview of one fixed file cannot change after it is presented. The
        // sheet is dismissed and re-presented for a different file.
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(url: url)
    }

    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        let url: URL

        init(url: URL) {
            self.url = url
        }

        func numberOfPreviewItems(in controller: QLPreviewController) -> Int {
            1
        }

        func previewController(_ controller: QLPreviewController,
                               previewItemAt index: Int) -> QLPreviewItem {
            // `NSURL` is what Quick Look wants; a Swift `URL` is bridged, but the cast has to be
            // spelled out or the protocol conformance is not seen.
            url as NSURL
        }
    }
}

/// Plays a video from a file on disk, with the system controls.
///
/// Separate from [QuickLookPreview] because Quick Look is a preview: it gives a still frame and a
/// play button, but no scrubbing worth using and no way to keep playing when the sheet is resized.
/// A gallery exists to watch the clips in it, so taps on a video land here.
///
/// The URL it receives is already readable: a sealed video has been decrypted into the downloads
/// directory before this sheet is presented. Nothing here knows about the container format.
struct VideoPlaybackView: View {
    let url: URL

    @Environment(\.dismiss) private var dismiss
    @State private var player: AVPlayer

    init(url: URL) {
        self.url = url
        _player = State(initialValue: AVPlayer(url: url))
    }

    var body: some View {
        NavigationView {
            VideoPlayer(player: player)
                .ignoresSafeArea()
                .navigationTitle(url.lastPathComponent)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("完成") {
                            player.pause()
                            dismiss()
                        }
                    }
                }
        }
        .onAppear { player.play() }
        .onDisappear { player.pause() }
    }
}
