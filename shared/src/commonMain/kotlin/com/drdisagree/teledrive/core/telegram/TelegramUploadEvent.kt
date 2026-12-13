package com.drdisagree.teledrive.core.telegram

sealed interface TelegramUploadEvent {

    data class Started(val temporaryMessageId: Long) : TelegramUploadEvent

    data class Progress(val transferredBytes: Long, val totalBytes: Long) : TelegramUploadEvent

    /**
     * [uploadedConfirmed] says whether the bytes are actually on the server, not merely whether
     * TDLib accepted the message.
     *
     * `sendMessage` answers as soon as the message exists locally: the transfer runs on afterwards
     * in the background. A caller that treats this event as "the file is now safe to delete" was
     * therefore free to remove the source out from under TDLib mid-upload - which is exactly how a
     * sealed upload (whose only copy is a staging file the caller owns) disappeared silently while
     * an ordinary upload, reading a user file that stays put, was unaffected.
     *
     * Defaults to true so every existing producer and consumer keeps its current behaviour; only a
     * caller that verified completion sets it.
     */
    data class Completed(
        val document: RemoteDocument,
        val uploadedConfirmed: Boolean = true,
    ) : TelegramUploadEvent
}
