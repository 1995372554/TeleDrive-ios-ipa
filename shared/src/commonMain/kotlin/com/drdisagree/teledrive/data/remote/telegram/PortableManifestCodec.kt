package com.drdisagree.teledrive.data.remote.telegram

import com.drdisagree.teledrive.core.crypto.CryptoKeys
import com.drdisagree.teledrive.core.crypto.EncryptedStream
import com.drdisagree.teledrive.core.crypto.WrappedKeyRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64

/**
 * The caption codec, in a form every target can run.
 *
 * Same two prefixes and same payloads as the JVM `ManifestCodec`, so a caption written by one
 * platform decodes on the other: `td1:` plus JSON in the clear, or `tde1:` plus base64 of an
 * AES-GCM blob of that JSON. Only the cipher differs - [EncryptedStream] here, `StreamCrypto`
 * there - and the two were verified to produce identical bytes.
 *
 * [Base64] is `kotlin.io.encoding`, which is stable in Kotlin 2.x, so this needs no opt-in and no
 * per-platform implementation. The JVM codec uses the same type.
 */
internal class PortableManifestCodec(
    private val encryptedStream: EncryptedStream,
    private val wrappedKeyRepository: WrappedKeyRepository,
    private val randomBytes: (Int) -> ByteArray
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encode(manifest: RemoteFileManifest, encrypt: Boolean): String {
        val fields = json.encodeToJsonElement(RemoteFileManifest.serializer(), manifest).jsonObject
        val payload = json.encodeToString(
            JsonObject.serializer(),
            ExtraFields.appendTo(fields, manifest.extra)
        )
        return if (encrypt) {
            val key = wrappedKeyRepository.getOrCreate(CryptoKeys.CONTENT)
            PREFIX_ENCRYPTED + Base64.encode(
                encryptedStream.encryptBytes(key, payload.encodeToByteArray(), randomBytes)
            )
        } else {
            PREFIX_PLAIN + payload
        }
    }

    fun decode(caption: String): RemoteFileManifest? = runCatching {
        when {
            caption.startsWith(PREFIX_PLAIN) -> parse(caption.removePrefix(PREFIX_PLAIN))

            caption.startsWith(PREFIX_ENCRYPTED) -> {
                // get(), not getOrCreate(): minting a key here would make every caption already
                // written under the real key permanently unreadable.
                val key = wrappedKeyRepository.get(CryptoKeys.CONTENT) ?: return null
                val plaintext = encryptedStream.decryptBytes(
                    key,
                    Base64.decode(caption.removePrefix(PREFIX_ENCRYPTED))
                )
                parse(plaintext.decodeToString())
            }

            else -> null
        }
    }.getOrNull()

    private fun parse(payload: String): RemoteFileManifest {
        val fields = json.parseToJsonElement(payload).jsonObject
        return json.decodeFromJsonElement(RemoteFileManifest.serializer(), fields).copy(
            extra = ExtraFields.unknownIn(fields, RemoteFileManifest.serializer().descriptor)
        )
    }

    fun isEncryptedManifest(caption: String): Boolean = caption.startsWith(PREFIX_ENCRYPTED)

    /** True when the caption is encrypted and no content key has been restored on this device. */
    fun isLocked(caption: String): Boolean =
        isEncryptedManifest(caption) && !wrappedKeyRepository.exists(CryptoKeys.CONTENT)

    companion object {
        private const val PREFIX_PLAIN = "td1:"
        private const val PREFIX_ENCRYPTED = "tde1:"
    }
}
