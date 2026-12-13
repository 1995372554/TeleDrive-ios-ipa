import Foundation

/// One glyph per kind of file.
///
/// A free function rather than a view, because three screens draw a file's icon outside a row - the
/// trash, the gallery grid and the saved-files list - and each of them had its own copy of this
/// switch before. Kept deliberately coarse: the point is that a photo looks different from a video
/// at a glance, not that every MIME type gets its own picture.
func mimeSymbol(_ mimeType: String) -> String {
    let mime = mimeType.lowercased()
    if mime.hasPrefix("image/") { return "photo" }
    if mime.hasPrefix("video/") { return "film" }
    if mime.hasPrefix("audio/") { return "waveform" }
    if mime == "application/pdf" { return "doc.richtext" }
    if mime.hasPrefix("text/") { return "doc.text" }
    if mime.contains("zip") || mime.contains("archive") || mime.contains("compressed") {
        return "archivebox"
    }
    return "doc"
}
