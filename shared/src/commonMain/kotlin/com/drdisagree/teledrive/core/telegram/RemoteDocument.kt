package com.drdisagree.teledrive.core.telegram

/** [remoteFileId] can change between sessions; [uniqueFileId] is the stable remote identity. */
data class RemoteDocument(
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val uniqueFileId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val caption: String,
    val dateSeconds: Int,
    val miniThumbnail: ByteArray? = null,
    /**
     * How the file is stored in Telegram.
     *
     * A drive listing has to know this because a photo arrives as `messagePhoto`, not as a
     * document, and re-uploading a copy has to preserve the kind - otherwise copying a picture
     * inside the drive would silently turn it into an attachment.
     */
    val mediaKind: TelegramMediaKind = TelegramMediaKind.DOCUMENT
) {
    override fun equals(other: Any?): Boolean =
        other is RemoteDocument && other.chatId == chatId && other.messageId == messageId

    override fun hashCode(): Int = 31 * chatId.hashCode() + messageId.hashCode()
}
