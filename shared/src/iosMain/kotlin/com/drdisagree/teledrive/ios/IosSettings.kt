package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import com.drdisagree.teledrive.core.telegram.TelegramProxy
import com.drdisagree.teledrive.core.telegram.TelegramProxyType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * The user's encryption preferences.
 *
 * Only two switches matter now: [encryptFiles] decides whether the next upload is sealed, and
 * [keyBackupCreated] gates that on a backup existing at all.
 *
 * That second one is not a UI nicety. The JVM build refuses to encrypt until a passphrase backup of
 * the content key exists, because the feature would otherwise be a trap: the content key lives
 * wrapped under the device root key, so losing the device - or reinstalling - loses the key, and
 * every sealed file becomes permanently unreadable. A backup is the only way back.
 *
 * [backupChatId] is the channel the user picked to hold that backup. It is stored here rather than
 * rediscovered so the same channel is used on every launch; zero means "not chosen yet", which is
 * what the settings screen keys off to demand a choice before encryption can be turned on.
 *
 * Stored as plain JSON under `datastore`: these are preferences, not secrets. The key material they
 * describe is elsewhere and stays sealed.
 */
internal class IosSettings(private val directories: IosStorageDirectories) {

    @Serializable
    private data class Payload(
        val version: Int = VERSION,
        /** Off by default, exactly like the JVM build; opt-in, never assumed. */
        val encryptFiles: Boolean = false,
        val keyBackupCreated: Boolean = false,
        /** The channel chosen to hold the key backup; zero means "not chosen yet". */
        val backupChatId: Long = 0L,
        /**
         * The drive chat last seen as the account's storage chat.
         *
         * No longer decides where the backup goes; kept because the folder index and the rest of the
         * JVM-shaped paths still ask for it.
         */
        val storageChatId: Long = 0L,
        /**
         * Whether the viewer may fetch the media on either side of the one being looked at.
         *
         * On by default, because swiping into a photo that then takes a second to appear is the
         * reason a viewer feels slow. Off is a legitimate choice too: paging through a channel of
         * hundred-megabyte videos costs a gigabyte of traffic for pictures nobody stopped on.
         */
        val prefetchNeighbors: Boolean = true,
        /**
         * The proxy the app should dial through, or all-empty when none is saved.
         *
         * Held here rather than in TDLib for the same reason the JVM build keeps its proxies in the
         * app database: resetting the account wipes TDLib's storage, and a proxy that lived only
         * there would vanish exactly when the user needs it to get back in. A nested object with a
         * default keeps an older `settings.json` readable, so the version does not move.
         */
        val proxy: ProxyPayload = ProxyPayload(),
        /**
         * Sealed staging containers an upload could not delete yet.
         *
         * A container is only removed once TDLib confirms the bytes are on the server; when that
         * confirmation never arrives the file has to stay, because deleting it is what breaks the
         * transfer. Recording the path here is how it still gets cleaned up - on the next launch,
         * where no upload is in flight and the file is provably unneeded. Defaulting to empty keeps
         * an older `settings.json` readable.
         */
        val stagingLeftovers: List<String> = emptyList(),
        /**
         * The account last seen signed in here.
         *
         * Kept so a launch can show who the app belongs to before Telegram answers - and so an
         * overwrite install, whose fresh container may have to sign in again, still shows the
         * account it is about to sign into instead of an empty app claiming to be new. It is a
         * display record only; the session itself lives in TDLib's database.
         */
        val account: AccountPayload = AccountPayload(),
        /**
         * Every route the user has saved, and which one is dialled.
         *
         * A list rather than the single [proxy] field: a route that works from home and one that
         * works on a carrier network are not alternatives to type in again each time. [proxy] stays
         * because it is what an older `settings.json` carries, and it is folded into this list the
         * first time the list is read.
         */
        val proxyProfiles: List<ProxyProfilePayload> = emptyList(),
        /** The id of the profile to dial; empty means "direct connection". */
        val activeProxyId: String = "",
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cached: Payload? = null

    fun encryptFiles(): Boolean = read().encryptFiles

    fun keyBackupCreated(): Boolean = read().keyBackupCreated

    fun backupChatId(): Long = read().backupChatId

    /**
     * True only when a sealed upload is actually possible right now.
     *
     * All three conditions are required and none is inferred from another: a backup can exist while
     * the switch is off, and the switch can be on from an earlier session whose backup was later
     * deleted.
     */
    fun shouldEncryptUploads(): Boolean = read().let {
        it.encryptFiles && it.keyBackupCreated && it.backupChatId != 0L
    }

    fun setEncryptFiles(enabled: Boolean) = write(read().copy(encryptFiles = enabled))

    fun setKeyBackupCreated(created: Boolean) = write(read().copy(keyBackupCreated = created))

    fun setBackupChatId(chatId: Long) = write(read().copy(backupChatId = chatId))

    fun storageChatId(): Long = read().storageChatId

    fun setStorageChatId(chatId: Long) = write(read().copy(storageChatId = chatId))

    fun prefetchNeighbors(): Boolean = read().prefetchNeighbors

    fun setPrefetchNeighbors(enabled: Boolean) =
        write(read().copy(prefetchNeighbors = enabled))

    /** The account last seen here, or null when nobody has ever signed in on this device. */
    fun account(): AccountPayload? = read().account.takeIf { it.userId != 0L }

    fun setAccount(account: AccountPayload) = write(read().copy(account = account))

    /** Remembers a staging container that must not be deleted until the next launch. */
    fun addStagingLeftover(path: String) {
        val current = read()
        if (path in current.stagingLeftovers) return
        // A cleanup list, not a history: the oldest entries are the least likely to still matter.
        write(
            current.copy(
                stagingLeftovers = (current.stagingLeftovers + path).takeLast(MAX_STAGING_LEFTOVERS),
            ),
        )
    }

    /** Hands back every recorded container and forgets them; the caller deletes the files. */
    fun takeStagingLeftovers(): List<String> {
        val current = read()
        if (current.stagingLeftovers.isEmpty()) return emptyList()
        write(current.copy(stagingLeftovers = emptyList()))
        return current.stagingLeftovers
    }

    /** The saved proxy, or null when none has been entered. */
    fun proxy(): ProxyPayload? = read().proxy.takeIf { it.port != 0 && it.host.isNotEmpty() }

    fun proxyEnabled(): Boolean = read().proxy.enabled

    fun setProxy(proxy: ProxyPayload) = write(read().copy(proxy = proxy))

    fun setProxyEnabled(enabled: Boolean) = write(read().copy(proxy = read().proxy.copy(enabled = enabled)))

    fun clearProxy() = write(read().copy(proxy = ProxyPayload()))

    /**
     * Every saved route, oldest first.
     *
     * The first call on an install that predates this list folds the single stored route into it,
     * so upgrading does not silently forget the proxy the user needed to reach Telegram at all. The
     * write is guarded by the emptiness of the list itself, so it happens exactly once.
     */
    fun proxyProfiles(): List<ProxyProfilePayload> {
        val current = read()
        if (current.proxyProfiles.isNotEmpty()) return current.proxyProfiles
        val legacy = current.proxy
        if (!legacy.isConfigured) return emptyList()
        val migrated = ProxyProfilePayload(
            id = LEGACY_PROXY_ID,
            label = legacy.host + ":" + legacy.port,
            type = legacy.type,
            host = legacy.host,
            port = legacy.port,
            username = legacy.username,
            password = legacy.password,
            secret = legacy.secret,
        )
        write(
            current.copy(
                proxyProfiles = listOf(migrated),
                activeProxyId = if (legacy.enabled) LEGACY_PROXY_ID else "",
            ),
        )
        return listOf(migrated)
    }

    fun setProxyProfiles(profiles: List<ProxyProfilePayload>) =
        write(read().copy(proxyProfiles = profiles))

    /** The id of the route to dial, or empty for a direct connection. */
    fun activeProxyId(): String = read().activeProxyId

    fun setActiveProxyId(id: String) = write(read().copy(activeProxyId = id))

    /** The route to dial right now, or null when none is active or it cannot be built. */
    fun activeProxy(): ProxyProfilePayload? {
        val id = read().activeProxyId
        if (id.isEmpty()) return null
        return proxyProfiles().firstOrNull { it.id == id && it.isConfigured }
    }

    private fun read(): Payload {
        cached?.let { return it }
        val bytes = readBytes(path()) ?: return Payload().also { cached = it }
        val parsed = runCatching { json.decodeFromString<Payload>(bytes.decodeToString()) }
            .getOrElse {
                // Unreadable preferences fall back to the safe defaults rather than failing the
                // launch: the worst case is an upload that is not sealed, which the user can
                // correct, while a crash here would take the whole app down.
                SafeLog.w(TAG, "settings unreadable; using defaults")
                Payload()
            }
            .takeIf { it.version == VERSION }
            ?: Payload()
        cached = parsed
        return parsed
    }

    private fun write(next: Payload) = runCatching {
        cached = next
        makeDirectory(directories.datastore)
        writeBytes(path(), json.encodeToString(next).encodeToByteArray())
    }.onFailure { SafeLog.w(TAG, "could not save settings", it) }.let { }

    private fun path(): String = directories.datastore + "/settings.json"

    private companion object {
        const val TAG = "IosSettings"

        /**
         * Bumped when the shape changes in a way a default cannot absorb. Deleting these costs the
         * user their switches, so this only moves for a breaking change. Dropping the thumbnail
         * switch is absorbable: an old file simply carries a key nothing reads.
         */
        const val VERSION: Int = 1

        /** Upper bound on the cleanup list so a long failure run cannot bloat settings.json. */
        const val MAX_STAGING_LEFTOVERS: Int = 64

        /** The id given to the single route an older build stored, when it is folded in. */
        const val LEGACY_PROXY_ID: String = "legacy"
    }
}

/**
 * The account last signed in on this device, as the settings file remembers it.
 *
 * Everything defaults to "unknown" so an older `settings.json` without this key decodes to the
 * empty value, and so a partial write cannot invent an id. [userId] being zero is the "nobody"
 * signal; a real Telegram id is always negative for chats and positive for users.
 */
@Serializable
data class AccountPayload(
    val userId: Long = 0L,
    val firstName: String = "",
    val lastName: String = "",
    val username: String = "",
    val phoneNumber: String = "",
) {
    /** The name to show: the two name fields joined, falling back to the username. */
    val displayName: String
        get() = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")
            .ifBlank { username }
}

/**
 * A saved proxy route.
 *
 * The variant is stored as a lowercase string rather than the enum: an enum round-trips through
 * JSON as an ordinal, so a build that ever reordered [TelegramProxyType] would silently read a
 * SOCKS5 entry back as MTPROTO and dial the wrong protocol. A name survives reordering.
 *
 * Every field defaults to "unset", which is also what makes this a safe `settings.json` addition:
 * an older file simply has no `proxy` key and decodes to the empty value.
 */
@Serializable
data class ProxyPayload(
    val type: String = TYPE_NONE,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
    val secret: String = "",
    /** Whether the app should dial through this route; separate from having entered one. */
    val enabled: Boolean = false,
) {

    /** True when this carries enough to build a route at all. */
    val isConfigured: Boolean get() = host.isNotEmpty() && port in 1..65535 && type != TYPE_NONE

    /** The route as the Telegram layer wants it, or null when this is not usable. */
    fun toProxy(): TelegramProxy? {
        if (!isConfigured) return null
        val kind = when (type) {
            TYPE_SOCKS5 -> TelegramProxyType.SOCKS5
            TYPE_HTTP -> TelegramProxyType.HTTP
            TYPE_MTPROTO -> TelegramProxyType.MTPROTO
            else -> return null
        }
        return TelegramProxy(
            type = kind,
            host = host,
            port = port,
            username = username.takeIf { it.isNotBlank() },
            password = password.takeIf { it.isNotBlank() },
            secret = secret.takeIf { it.isNotBlank() },
        )
    }

    companion object {
        const val TYPE_NONE = ""
        const val TYPE_SOCKS5 = "socks5"
        const val TYPE_HTTP = "http"
        const val TYPE_MTPROTO = "mtproto"

        /** Turns a live route back into the storable form, keeping the on/off flag. */
        fun from(proxy: TelegramProxy, enabled: Boolean): ProxyPayload = ProxyPayload(
            type = when (proxy.type) {
                TelegramProxyType.SOCKS5 -> TYPE_SOCKS5
                TelegramProxyType.HTTP -> TYPE_HTTP
                TelegramProxyType.MTPROTO -> TYPE_MTPROTO
            },
            host = proxy.host,
            port = proxy.port,
            username = proxy.username.orEmpty(),
            password = proxy.password.orEmpty(),
            secret = proxy.secret.orEmpty(),
            enabled = enabled,
        )
    }
}

/**
 * One named route in the proxy list.
 *
 * [id] is what the list orders and selects by; it is generated when the row is created and never
 * changes, so renaming a route keeps it active and keeps any test result attached to it. [label] is
 * free text because "家里" and "公司 wifi" are what a person recognises, while a host:port pair is
 * what they have to retype into a router page.
 */
@Serializable
data class ProxyProfilePayload(
    val id: String = "",
    val label: String = "",
    val type: String = ProxyPayload.TYPE_NONE,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
    val secret: String = "",
) {

    /** True when this can be dialled; a half-filled row still shows in the list but is not used. */
    val isConfigured: Boolean
        get() = id.isNotEmpty() && host.isNotEmpty() && port in 1..65535 && type != ProxyPayload.TYPE_NONE

    /** What the row reads as when the user never gave it a name. */
    val displayLabel: String
        get() = label.ifBlank { if (host.isEmpty()) "未命名代理" else host + ":" + port }

    fun toProxy(): TelegramProxy? = ProxyPayload(
        type = type,
        host = host,
        port = port,
        username = username,
        password = password,
        secret = secret,
    ).toProxy()

    companion object {

        /** A new profile, with an id stable enough to survive a rename. */
        fun create(id: String, label: String): ProxyProfilePayload =
            ProxyProfilePayload(id = id, label = label)
    }
}
