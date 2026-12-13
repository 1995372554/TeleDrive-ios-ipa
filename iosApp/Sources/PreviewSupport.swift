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
