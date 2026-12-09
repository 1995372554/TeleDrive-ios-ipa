package com.drdisagree.teledrive.core.telegram

/**
 * How a file should be stored in Telegram.
 *
 * This is not cosmetic. Telegram keeps photos, videos and documents in separate buckets, and a
 * photo sent as a document is not downloadable as a photo: it renders as a generic attachment,
 * does not appear under the photo filter, and gets no server-side preview or streaming. Sending
 * everything as [DOCUMENT] is what made pictures and videos look like they had not been uploaded
 * at all.
 */
enum class TelegramMediaKind {
    PHOTO,
    VIDEO,
    DOCUMENT;

    companion object {

        /**
         * Picks the kind from a MIME type, which is what the file picker reports.
         *
         * The MIME type wins over the extension because iOS hands photo-library assets over with
         * an accurate type but an invented filename such as `IMG_0001.HEIC`. A file with no type
         * at all is treated as a document: guessing a picture type from an extension has already
         * caused a PDF named `scan.jpg` to be rejected by Telegram's photo validator.
         *
         * A block comment cannot contain a slash-star pair, not even inside backticks: Kotlin
         * nests block comments, so the nested comment swallows the rest of the file.
         */
        fun fromMimeType(mimeType: String?): TelegramMediaKind {
            val normalised = mimeType?.trim()?.lowercase().orEmpty()
            return when {
                normalised.startsWith("image/") -> PHOTO
                normalised.startsWith("video/") -> VIDEO
                else -> DOCUMENT
            }
        }
    }
}
