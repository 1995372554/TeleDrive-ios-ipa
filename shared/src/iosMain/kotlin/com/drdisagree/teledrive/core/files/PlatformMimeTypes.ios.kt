package com.drdisagree.teledrive.core.files

/**
 * MIME lookup for iOS.
 *
 * The desktop implementation leans on `URLConnection`, and Android on `MimeTypeMap`; neither
 * exists here. Rather than binding a Foundation or UniformTypeIdentifiers call whose Kotlin/Native
 * signature cannot be exercised from this repository's CI, the table is written out in plain
 * Kotlin. That keeps the mapping identical on every platform and testable without an Apple SDK.
 */
internal actual fun platformMimeTypeFromExtension(extension: String): String? =
    MIME_TYPES[extension.lowercase().removePrefix(".")]

private val MIME_TYPES: Map<String, String> = buildMap {
    // Documents
    put("pdf", "application/pdf")
    put("doc", "application/msword")
    put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
    put("xls", "application/vnd.ms-excel")
    put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    put("ppt", "application/vnd.ms-powerpoint")
    put("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation")
    put("odt", "application/vnd.oasis.opendocument.text")
    put("ods", "application/vnd.oasis.opendocument.spreadsheet")
    put("odp", "application/vnd.oasis.opendocument.presentation")
    put("epub", "application/epub+zip")
    put("rtf", "application/rtf")
    put("csv", "text/csv")
    put("txt", "text/plain")
    put("md", "text/markdown")
    put("log", "text/plain")
    put("ini", "text/plain")
    put("json", "application/json")
    put("xml", "application/xml")
    put("html", "text/html")
    put("htm", "text/html")
    put("yaml", "text/yaml")
    put("yml", "text/yaml")

    // Archives
    put("zip", "application/zip")
    put("7z", "application/x-7z-compressed")
    put("rar", "application/vnd.rar")
    put("tar", "application/x-tar")
    put("gz", "application/gzip")
    put("bz2", "application/x-bzip2")
    put("xz", "application/x-xz")
    put("apk", "application/vnd.android.package-archive")
    put("ipa", "application/octet-stream")
    put("iso", "application/x-iso9660-image")
    put("dmg", "application/x-apple-diskimage")

    // Images
    put("jpg", "image/jpeg")
    put("jpeg", "image/jpeg")
    put("png", "image/png")
    put("gif", "image/gif")
    put("webp", "image/webp")
    put("bmp", "image/bmp")
    put("tif", "image/tiff")
    put("tiff", "image/tiff")
    put("heic", "image/heic")
    put("heif", "image/heif")
    put("avif", "image/avif")
    put("svg", "image/svg+xml")
    put("ico", "image/vnd.microsoft.icon")
    put("raw", "image/x-dcraw")

    // Video
    put("mp4", "video/mp4")
    put("m4v", "video/x-m4v")
    put("mov", "video/quicktime")
    put("mkv", "video/x-matroska")
    put("avi", "video/x-msvideo")
    put("wmv", "video/x-ms-wmv")
    put("flv", "video/x-flv")
    put("webm", "video/webm")
    put("mpg", "video/mpeg")
    put("mpeg", "video/mpeg")
    put("ts", "video/mp2t")
    put("3gp", "video/3gpp")

    // Audio
    put("mp3", "audio/mpeg")
    put("m4a", "audio/mp4")
    put("aac", "audio/aac")
    put("wav", "audio/wav")
    put("flac", "audio/flac")
    put("ogg", "audio/ogg")
    put("opus", "audio/opus")
    put("wma", "audio/x-ms-wma")
    put("amr", "audio/amr")
    put("aiff", "audio/aiff")

    // Fonts and code
    put("ttf", "font/ttf")
    put("otf", "font/otf")
    put("woff", "font/woff")
    put("woff2", "font/woff2")

    // Executables and sources, kept as text or octet streams so they remain previewable
    put("exe", "application/vnd.microsoft.portable-executable")
    put("dll", "application/vnd.microsoft.portable-executable")
    put("so", "application/x-sharedlib")
    put("kt", "text/plain")
    put("java", "text/plain")
    put("py", "text/plain")
    put("js", "text/javascript")
    put("ts", "text/plain")
    put("c", "text/plain")
    put("h", "text/plain")
    put("cpp", "text/plain")
    put("cs", "text/plain")
    put("go", "text/plain")
    put("rs", "text/plain")
    put("swift", "text/plain")
    put("sh", "text/plain")
    put("bat", "text/plain")
    put("gradle", "text/plain")
    put("toml", "text/plain")
}
