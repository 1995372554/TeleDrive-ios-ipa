package com.drdisagree.teledrive.core.telegram.tdjson

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.telegram.CodeDeliveryChannel
import com.drdisagree.teledrive.core.telegram.MessageChange
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.RemoteDocumentPage
import com.drdisagree.teledrive.core.telegram.StorageChannel
import com.drdisagree.teledrive.core.telegram.TelegramAuthState
import com.drdisagree.teledrive.core.telegram.TelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramConnectionState
import com.drdisagree.teledrive.core.telegram.TelegramCredentials
import com.drdisagree.teledrive.core.telegram.TelegramDownloadEvent
import com.drdisagree.teledrive.core.telegram.TelegramException
import com.drdisagree.teledrive.core.telegram.TelegramFileInfo
import com.drdisagree.teledrive.core.telegram.TelegramLimits
import com.drdisagree.teledrive.core.telegram.TelegramProxy
import com.drdisagree.teledrive.core.telegram.TelegramProxyType
import com.drdisagree.teledrive.core.telegram.TelegramUploadEvent
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.domain.model.Country
import com.drdisagree.teledrive.domain.model.LinkMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [TelegramClient] backed by TDLib's JSON interface.
 *
 * The iOS counterpart of `DesktopTelegramClient`. Everything in this file is platform independent
 * on purpose: the only Apple-specific code in the app is the ~40 line [TdJsonTransport] that
 * forwards to `td_send` / `td_receive`, which keeps this protocol layer type checked and unit
 * tested on any machine.
 */
class TdJsonTelegramClient(
    private val transport: TdJsonTransport,
    private val scope: CoroutineScope,
    private val databaseKey: ByteArray,
    private val filesDirectory: String,
    private val clientVersion: String,
    private val readFile: (String) -> ByteArray?,
    /** Deletes the TDLib database directory when the key handshake hits a broken db. */
    private val wipeDatabaseDirectory: (String) -> Unit = {},
) : TelegramClient {

    /**
     * The single engine instance behind this client. The facade starts and stops THIS engine -
     * constructing a second one over the same transport would let two receive loops race for
     * td_receive, randomly swallowing updates into an engine nobody listens to.
     */
    val engine: TdJsonEngine = TdJsonEngine(transport, scope)

    private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Uninitialized)
    override val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()

    private val _connectionState =
        MutableStateFlow(TelegramConnectionState.WAITING_FOR_NETWORK)
    override val connectionState: StateFlow<TelegramConnectionState> = _connectionState.asStateFlow()

    private val fileUpdates = MutableSharedFlow<TdJson.Obj>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val messageUpdates = MutableSharedFlow<TdJson.Obj>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val startLock = Mutex()
    private var started = false
    private var credentials: TelegramCredentials? = null

    /** Last proxy id handed out by `addProxy`, needed by `pingProxy`. */
    private var lastProxyId: Int? = null

    /** File ids this session has downloaded, so "clear downloads" can delete them one by one. */
    private val downloadedFileIds = LinkedHashSet<Int>()

    override suspend fun start(credentials: TelegramCredentials) {
        startLock.withLock {
            if (started) return
            this.credentials = credentials
            engine.setListener { onUpdate(it) }
            engine.start()
            started = true
            // The first request to a client id is what makes TDLib create the instance and
            // start emitting updates - td_json_client.h: "The TDLib instance will not send
            // updates until the first request is sent to it". getOption(version) is the
            // cheapest such request. td_execute cannot replace it: the synchronous interface
            // never touches the instance, so without this send the waitTdlibParameters update
            // never arrives and sign-in waits forever - the exact symptom on the device.
            // Best effort only: if this probe times out (it did on the device right after a
            // rebuild), the next real request wakes TDLib just the same - an exception here
            // would kill the handshake coroutine before setTdlibParameters ever runs.
            val version = runCatching {
                engine.send(
                    TdRequestBuilder("getOption").str("name", "version"),
                    timeout = 10.seconds,
                    allowError = true,
                )
            }.onFailure {
                SafeLog.w(TAG, "version probe failed; continuing", it)
            }.getOrNull()
            SafeLog.d(TAG, "TDLib ${version?.stringOrNull("value") ?: "?"} starting")
        }
    }

    /**
     * Hands TDLib its settings, including the database key.
     *
     * The shape of this request tracks TDLib 1.8.66 and is not interchangeable with older
     * releases. Up to 1.8.7 the schema declared a `tdlibParameters` object that had no key field,
     * and the key arrived later through checkDatabaseEncryptionKey - which re-encrypts the
     * database with `SELECT sqlcipher_export(...)`. That step failed on every launch of the
     * previous build, so sign-in never left Initializing. From 1.8.8 the object was flattened
     * into 15 fields on setTdlibParameters itself, `database_encryption_key` among them, and
     * checkDatabaseEncryptionKey disappeared. This is the same call the Android and desktop
     * clients make.
     */
    private suspend fun sendTdlibParameters() {
        // Claimed before the request goes out: the waitTdlibParameters update and the explicit
        // call after a rebuild can otherwise both pass the guard and send the request twice.
        if (parametersSent) return
        parametersSent = true
        val creds = credentials ?: return
        val response = engine.send(
            TdRequestBuilder("setTdlibParameters")
                .bool("use_test_dc", false)
                .str("database_directory", "$filesDirectory/tdlib-db")
                .str("files_directory", "$filesDirectory/tdlib-files")
                // bytes is base64 in the JSON interface. An empty value is not "no encryption":
                // TdDb::as_db_key turns an empty key into the fixed raw key "cucumber", so the
                // database is encrypted either way. Passing the real key is therefore the honest
                // choice, and it is what makes the 401 below a meaningful signal.
                .raw("database_encryption_key", TdJson.Str(databaseKey.base64Encode()))
                .bool("use_file_database", true)
                .bool("use_chat_info_database", true)
                .bool("use_message_database", true)
                .bool("use_secret_chats", false)
                .int("api_id", creds.apiId)
                .str("api_hash", creds.apiHash)
                .str("system_language_code", "en")
                .str("device_model", "iPhone")
                .str("system_version", "iOS")
                .str("application_version", clientVersion),
            timeout = 60.seconds,
            allowError = true,
        )
        // The response is logged, not dropped: with allowError the error object comes back as a
        // value, and a silent swallow here is exactly how a stuck "Initializing" with no message
        // presents itself.
        SafeLog.d(TAG, "setTdlibParameters -> " + response.typeName() + " " + response.toString().take(300))
        if (response.typeName() != "error") return
        parametersSent = false
        val code = response.intOrNull("code")
        // 401 "Wrong database encryption key" means the directory holds a database written under
        // a key this install no longer has - a reinstall, or the earlier builds that created the
        // file before the key existed. Nothing can open it, so the only way forward is a new one.
        if (code == WRONG_DATABASE_KEY_CODE) {
            if (!databaseRebuilt) scope.launch { rebuildDatabase() }
            return
        }
        // Anything else is reported instead of retried blind: a rebuild would just delete a
        // database that may be perfectly good and reproduce the same failure.
        _authState.value = TelegramAuthState.Failed(
            response.stringOrNull("message") ?: "Telegram refused the client parameters (code $code)"
        )
    }

    private var parametersSent = false

    /** Set once the broken-database rebuild has run; a second failure must not loop. */
    private var databaseRebuilt = false

    /**
     * Tears down TDLib, deletes the broken database and redrives the handshake from scratch
     * on a brand-new instance. Must run off the update processor - see the launch above.
     */
    private suspend fun rebuildDatabase() {
        databaseRebuilt = true
        SafeLog.d(TAG, "rebuilding the TDLib database from scratch")
        val credentials = credentials
        if (credentials == null) {
            SafeLog.w(TAG, "no credentials bound; cannot restart the handshake")
            return
        }
        // close() now blocks until TDLib reports authorizationStateClosed, so by the time it
        // returns the old instance has released td.binlog. A short grace period covers the last
        // file handles being dropped by the OS.
        engine.close()
        delay(500)
        runCatching { wipeDatabaseDirectory("$filesDirectory/tdlib-db") }
            .onFailure { SafeLog.w(TAG, "database wipe failed", it) }
        parametersSent = false
        started = false
        engine.restart()
        start(credentials)
        sendTdlibParameters()
    }

    // ---------------------------------------------------------------------------------------
    // Updates
    // ---------------------------------------------------------------------------------------

    private suspend fun onUpdate(update: TdJson.Obj) {
        when (val type = update.typeName()) {
            "updateAuthorizationState" ->
                applyAuthorizationState(update.objOrNull("authorization_state"))

            "updateConnectionState" -> _connectionState.value = connectionStateOf(
                update.objOrNull("state")?.typeName(),
            )

            "updateFile" -> fileUpdates.tryEmit(update)

            "updateNewMessage", "updateMessageContent", "updateMessageEdited",
            "updateDeleteMessages", "updateDeleteMessagesByDay",
            -> messageUpdates.tryEmit(update)

            else -> SafeLog.d(TAG, "unhandled update $type")
        }
    }

    private suspend fun applyAuthorizationState(state: TdJson.Obj?) {
        if (state == null) return
        val next = when (val type = state.typeName()) {
            "authorizationStateWaitTdlibParameters" -> {
                sendTdlibParameters()
                TelegramAuthState.Initializing
            }

            // No authorizationStateWaitEncryptionKey: TDLib 1.8.66 takes the key inside
            // setTdlibParameters, so the state cannot occur. A replay from an old cached update
            // must not resurrect the removed handshake, hence no branch.

            "authorizationStateWaitPhoneNumber" -> TelegramAuthState.WaitingForPhoneNumber

            "authorizationStateWaitOtherDeviceConfirmation" ->
                TelegramAuthState.WaitingForQrScan(state.stringOrNull("link") ?: "")

            "authorizationStateWaitCode" -> {
                val info = state.objOrNull("code_info")
                TelegramAuthState.WaitingForCode(
                    phoneNumber = info?.stringOrNull("phone_number") ?: "",
                    channel = codeDelivery(info?.objOrNull("type")?.typeName()),
                    codeLength = info?.intOrNull("code_length"),
                    resendTimeoutSeconds = 0,
                )
            }

            "authorizationStateWaitEmailAddress" -> TelegramAuthState.WaitingForEmailAddress

            "authorizationStateWaitEmailCode" -> {
                val info = state.objOrNull("code_info")
                TelegramAuthState.WaitingForEmailCode(
                    emailPattern = info?.stringOrNull("email_address_pattern") ?: "",
                    codeLength = info?.intOrNull("code_length"),
                )
            }

            "authorizationStateWaitRegistration" -> TelegramAuthState.RegistrationRequired

            "authorizationStateWaitPassword" ->
                TelegramAuthState.WaitingForPassword(state.stringOrNull("password_hint"))

            "authorizationStateReady" -> TelegramAuthState.Ready
            "authorizationStateLoggingOut" -> TelegramAuthState.LoggingOut
            "authorizationStateClosing" -> TelegramAuthState.LoggingOut
            "authorizationStateClosed" -> TelegramAuthState.Closed
            else -> TelegramAuthState.Initializing
        }
        _authState.value = next
        SafeLog.d(TAG, "auth $next")
    }

    private fun connectionStateOf(type: String?): TelegramConnectionState = when (type) {
        "connectionStateWaitingForNetwork" -> TelegramConnectionState.WAITING_FOR_NETWORK
        "connectionStateConnecting" -> TelegramConnectionState.CONNECTING
        "connectionStateConnectingToProxy" -> TelegramConnectionState.CONNECTING
        "connectionStateUpdating" -> TelegramConnectionState.UPDATING
        "connectionStateReady" -> TelegramConnectionState.READY
        else -> TelegramConnectionState.CONNECTING
    }

    private fun codeDelivery(type: String?): CodeDeliveryChannel = when (type) {
        "codeTypeTelegramMessage" -> CodeDeliveryChannel.TELEGRAM_APP
        "codeTypeSms" -> CodeDeliveryChannel.SMS
        "codeTypeCall" -> CodeDeliveryChannel.CALL
        "codeTypeFlashCall" -> CodeDeliveryChannel.FLASH_CALL
        "codeTypeMissedCall" -> CodeDeliveryChannel.MISSED_CALL
        "codeTypeFragment" -> CodeDeliveryChannel.FRAGMENT
        "codeTypeFirebaseAndroid", "codeTypeFirebaseIos" -> CodeDeliveryChannel.FIREBASE
        "codeTypeEmailAddress" -> CodeDeliveryChannel.EMAIL
        else -> CodeDeliveryChannel.OTHER
    }

    // ---------------------------------------------------------------------------------------
    // Authentication
    // ---------------------------------------------------------------------------------------

    override suspend fun submitPhoneNumber(phoneNumber: String) {
        engine.send(
            TdRequestBuilder("setAuthenticationPhoneNumber")
                .str("phone_number", phoneNumber)
                .obj(
                    "settings",
                    tdObject("phoneNumberAuthenticationSettings") {
                        it.bool("allow_flash_call", false)
                        it.bool("allow_missed_call", false)
                        it.bool("is_current_phone_number", false)
                        it.bool("has_unknown_phone_number", false)
                        it.bool("allow_sms_retriever_api", false)
                    },
                ),
            allowError = true,
        )
    }

    override suspend fun requestQrCodeAuthentication() {
        engine.send(
            // Empty, not omitted: TDLib's JSON reader turns a missing field into null and then
            // hands the C++ side a null vector, which it dereferences without checking.
            TdRequestBuilder("requestQrCodeAuthentication").nums("other_user_ids", emptyList()),
            allowError = true,
        )
    }

    /**
     * Puts sign-in back to its first step without losing the session.
     *
     * `destroy` alone was the whole implementation, and it left the app unable to go back: TDLib
     * tears the instance down, a fresh one asks for its parameters, and because nothing sent them
     * again every later attempt sat in `authorizationStateWaitTdlibParameters` - the "Starting"
     * screen with no way forward and no way back. Signing out and signing in again is what makes
     * this a *restart*: it re-drives the same handshake [start] and [sendTdlibParameters] run at
     * launch, on a new client id, over the database that is already on disk. A stored session is
     * therefore restored rather than thrown away, and the user lands either at the code prompt or
     * straight back in ready state.
     */
    override suspend fun restartAuthentication() {
        val creds = credentials
        if (creds == null) {
            SafeLog.w(TAG, "restart requested before any credentials were bound")
            _authState.value = TelegramAuthState.Uninitialized
            return
        }
        SafeLog.d(TAG, "restarting authentication on a fresh TDLib instance")
        // close() waits for authorizationStateClosed and for the receive loop to unwind, so the
        // old instance has released td.binlog by the time restart() creates the next one.
        engine.close()
        delay(RESTART_SETTLE_MS)
        parametersSent = false
        started = false
        engine.restart()
        start(creds)
        // start() only starts the loops; the parameters go out here as well because a session
        // database that still holds its authorization state answers waitTdlibParameters before
        // this coroutine resumes, and that path already sends them - the guard is idempotent.
        sendTdlibParameters()
    }

    override suspend fun submitEmailAddress(email: String) {
        engine.send(
            TdRequestBuilder("setAuthenticationEmailAddress").str("email_address", email),
            allowError = true,
        )
    }

    override suspend fun submitEmailCode(code: String) {
        engine.send(
            TdRequestBuilder("checkAuthenticationEmailCode")
                .obj("code", tdObject("emailAddressAuthenticationCode") { it.str("code", code) }),
            allowError = true,
        )
    }

    override suspend fun submitCode(code: String) {
        engine.send(
            TdRequestBuilder("checkAuthenticationCode").str("code", code),
            allowError = true,
        )
    }

    override suspend fun submitPassword(password: String) {
        engine.send(
            TdRequestBuilder("checkAuthenticationPassword").str("password", password),
            allowError = true,
        )
    }

    override suspend fun resendCode() {
        engine.send(
            TdRequestBuilder("resendAuthenticationCode")
                .obj("reason", tdObject("resendCodeReasonUserRequest")),
            allowError = true,
        )
    }

    override suspend fun logout() {
        engine.send(TdRequestBuilder("logOut"), timeout = 30.seconds, allowError = true)
        _authState.value = TelegramAuthState.LoggingOut
    }

    // ---------------------------------------------------------------------------------------
    // Account
    // ---------------------------------------------------------------------------------------

    override suspend fun getCurrentUser(): TelegramUser {
        val me = engine.send(TdRequestBuilder("getMe"))
        val usernames = me.objOrNull("usernames")
            ?.arrayOrNull("active_usernames")
            ?.items
            ?.firstOrNull()
            ?.asString()
        return TelegramUser(
            id = me.longOrNull("id") ?: 0L,
            firstName = me.stringOrNull("first_name") ?: "",
            lastName = me.stringOrNull("last_name") ?: "",
            username = usernames,
            phoneNumber = me.stringOrNull("phone_number") ?: "",
            isPremium = me.boolOrNull("is_premium") ?: false,
        )
    }

    override suspend fun getLimits(): TelegramLimits {
        val premium = runCatching { getCurrentUser().isPremium }.getOrDefault(false)
        return TelegramLimits.forPremium(premium)
    }

    // ---------------------------------------------------------------------------------------
    // Proxies
    // ---------------------------------------------------------------------------------------

    override suspend fun applyProxy(proxy: TelegramProxy?) {
        if (proxy == null) {
            engine.send(TdRequestBuilder("disableProxy"), allowError = true)
            lastProxyId = null
            return
        }
        val added = engine.send(
            // Since 1.8.x the server/port/type triple lives inside a `proxy` constructor; the
            // flat form this call used to send is a different (older) shape and is ignored.
            TdRequestBuilder("addProxy")
                .obj("proxy", proxyObject(proxy))
                .bool("enable", true)
                .str("comment", ""),
            allowError = true,
        )
        val id = added.intOrNull("id")
        if (id != null) {
            lastProxyId = id
            engine.send(
                TdRequestBuilder("enableProxy").int("proxy_id", id),
                allowError = true,
            )
        }
    }

    override suspend fun testProxy(proxy: TelegramProxy) {
        val id = lastProxyId ?: run {
            applyProxy(proxy)
            lastProxyId
        } ?: throw TelegramException(-1, "Proxy was not registered")
        engine.send(
            // pingProxy measures a proxy description, not a registered id - enableProxy is what
            // consumes ids. Sending proxy_id reached TDLib as an unknown field and the request
            // was answered with an empty proxy (nullptr dereference territory).
            TdRequestBuilder("pingProxy").obj("proxy", proxyObject(proxy)),
            timeout = 60.seconds,
            allowError = true,
        )
    }

    /** formattedText with no entities, which is what plain bodies always need. */
    private fun formattedText(text: String): TdJson.Obj = tdObject("formattedText") {
        it.str("text", text)
        it.arr("entities", TdJson.Arr(emptyList()))
    }

    /** messageSendOptions with every flag at its default: a plain, immediate, unthreaded send. */
    private fun defaultSendOptions(): TdJson.Obj = tdObject("messageSendOptions") { o ->
        // Both are optional objects; an invented inputSuggestedPostInfo made TDLib validate a
        // suggested post that was never requested.
        o.raw("suggested_post_info", TdJson.Null)
        o.bool("disable_notification", false)
        o.bool("from_background", false)
        o.bool("protect_content", false)
        o.bool("allow_paid_broadcast", false)
        o.num("paid_message_star_count", 0)
        o.bool("update_order_of_installed_sticker_sets", false)
        o.raw("scheduling_state", TdJson.Null)
        o.num("effect_id", 0)
        o.int("sending_id", 0)
        o.bool("only_preview", false)
    }

    /** The `proxy` constructor: server, port and the type variant, as one object. */
    private fun proxyObject(proxy: TelegramProxy): TdJson.Obj = tdObject("proxy") {
        it.str("server", proxy.host)
        it.int("port", proxy.port)
        it.obj("type", proxyType(proxy))
    }

    private fun proxyType(proxy: TelegramProxy): TdJson.Obj = when (proxy.type) {
        TelegramProxyType.SOCKS5 -> tdObject("proxyTypeSocks5") {
            it.strOrNull("username", proxy.username)
            it.strOrNull("password", proxy.password)
        }

        TelegramProxyType.HTTP -> tdObject("proxyTypeHttp") {
            it.strOrNull("username", proxy.username)
            it.strOrNull("password", proxy.password)
            it.bool("http_only", true)
        }

        TelegramProxyType.MTPROTO -> tdObject("proxyTypeMtproto") {
            it.str("secret", proxy.secret ?: "")
        }
    }

    /**
     * Forces a fresh connection attempt.
     *
     * There is no `reconnect` function in the TDLib API - sending one is silently pointless.
     * Dropping the network to `none` and restoring `other` is what actually makes the client
     * tear the sockets down and dial again.
     */
    override suspend fun reconnect() {
        engine.send(
            TdRequestBuilder("setNetworkType").obj("type", tdObject("networkTypeNone")),
            allowError = true,
        )
        engine.send(
            TdRequestBuilder("setNetworkType").obj("type", tdObject("networkTypeOther")),
            allowError = true,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Chats
    // ---------------------------------------------------------------------------------------

    /**
     * Finds the drives of this account.
     *
     * [knownChatIds] is only a hint: it is the list the shell remembered, which is empty on a
     * fresh install and stale when a drive was created on another device. The authoritative
     * answer comes from Telegram itself, so the hint is merged with a server search and a scan of
     * both chat lists. Without that, a drive created by the Android build is invisible here.
     */
    override suspend fun listStorageChannels(knownChatIds: List<Long>): List<StorageChannel> {
        awaitAuthorized()

        val known = validateCandidates(knownChatIds.toSet())
        val knownIds = known.map { it.chatId }.toHashSet()

        val candidates = LinkedHashSet<Long>()
        collectSearchResults(candidates)
        // A drive is a channel the user owns. Telegram hides own channels without a username from
        // the search index for a while after they are created, so the chat lists are needed too.
        for (chatList in listOf("chatListMain", "chatListArchive")) {
            loadEveryChat(chatList)
            val listed = engine.send(
                TdRequestBuilder("getChats")
                    .obj("chat_list", tdObject(chatList))
                    .int("limit", CHAT_LIST_LIMIT),
                allowError = true,
            )
            listed.arrayOrNull("chat_ids")?.items?.forEach { id ->
                id.asLong()?.let { candidates.add(it) }
            }
        }

        val discovered = validateCandidates(candidates.filterNot { it in knownIds }.toSet())
        val all = (known + discovered).sortedByDescending { it.documentCount }
        SafeLog.d(TAG, "Drives: ${all.size} found, ${known.size} already known")
        return all
    }

    /** Server search first: it answers before the local chat list has synced after sign in. */
    private suspend fun collectSearchResults(into: MutableSet<Long>) {
        for (type in listOf("searchChatsOnServer", "searchChats")) {
            val found = engine.send(
                TdRequestBuilder(type)
                    .str("query", STORAGE_TITLE)
                    .raw("type_filter", TdJson.Null)
                    .int("limit", CHAT_SEARCH_LIMIT),
                allowError = true,
            )
            if (found.typeName() == "error") {
                SafeLog.d(TAG, "$type failed: " + (found.stringOrNull("message") ?: "?"))
                continue
            }
            found.arrayOrNull("chat_ids")?.items?.forEach { id -> id.asLong()?.let { into.add(it) } }
        }
    }

    /**
     * TDLib loads a chat list page by page and answers 404 once the list is exhausted, so each
     * page needs a moment to arrive before the next request.
     */
    private suspend fun loadEveryChat(chatList: String) {
        var page = 0
        while (page < MAX_CHAT_LIST_PAGES) {
            page++
            val loaded = engine.send(
                TdRequestBuilder("loadChats")
                    .obj("chat_list", tdObject(chatList))
                    .int("limit", CHAT_LIST_PAGE),
                allowError = true,
            )
            if (loaded.typeName() == "error") return
            delay(CHAT_LIST_SETTLE_MS)
        }
    }

    /** Only an own private channel carrying the drive title counts as a drive. */
    private suspend fun validateCandidates(candidates: Set<Long>): List<StorageChannel> =
        candidates.mapNotNull { chatId ->
            runCatching { channelOf(chatId) }.getOrNull()
        }

    private suspend fun channelOf(chatId: Long): StorageChannel? {
        val chat = engine.send(
            TdRequestBuilder("getChat").num("chat_id", chatId),
            allowError = true,
        )
        if (chat.typeName() == "error") return null
        val title = chat.stringOrNull("title") ?: return null
        val type = chat.objOrNull("type") ?: return null
        if (type.typeName() != "chatTypeSupergroup") return null
        val isChannel = type.boolOrNull("is_channel") ?: false
        if (!isChannel) return null
        val supergroupId = type.longOrNull("supergroup_id") ?: return null
        // A marker is written by this app and by the desktop client, so a drive stays
        // recognised after its channel is renamed. Only unmarked channels must still carry
        // the drive title.
        val marked = hasStorageMarker(supergroupId)
        if (!marked && !isDriveTitle(title)) return null
        if (!isOwnPrivateChannel(supergroupId)) return null
        if (!marked) writeMarker(chatId, "")
        val photo = chat.objOrNull("photo")
            ?.objOrNull("small")
            ?.objOrNull("local")
            ?.stringOrNull("path")
            ?.takeIf { it.isNotEmpty() }
        return StorageChannel(
            chatId = chatId,
            title = title,
            documentCount = documentCount(chatId),
            photoPath = photo,
        )
    }

    /** A drive is a channel this account created and never published a username on. */
    private suspend fun isOwnPrivateChannel(supergroupId: Long): Boolean {
        val supergroup = engine.send(
            TdRequestBuilder("getSupergroup").num("supergroup_id", supergroupId),
            allowError = true,
        )
        if (supergroup.typeName() == "error") return false
        val status = supergroup.objOrNull("status")?.typeName()
        if (status != "chatMemberStatusCreator") return false
        val usernames = supergroup.objOrNull("usernames")
            ?.arrayOrNull("active_usernames")
            ?.items
            .orEmpty()
        return usernames.isEmpty()
    }

    /**
     * User files only.
     *
     * `getSupergroupFullInfo` carries no message count, so the count has to come from a document
     * search. The bookkeeping documents the client stores inside the drive are not user files and
     * are subtracted.
     */
    private suspend fun documentCount(chatId: Long): Int {
        val total = documentCount(chatId, "")
        if (total == 0) return 0
        var internal = 0
        for (name in INTERNAL_DOCUMENT_NAMES) internal += documentCount(chatId, name)
        return (total - internal).coerceAtLeast(0)
    }

    private suspend fun documentCount(chatId: Long, query: String): Int {
        val found = engine.send(
            TdRequestBuilder("searchChatMessages")
                .num("chat_id", chatId)
                .raw("topic_id", TdJson.Null)
                .str("query", query)
                .raw("sender_id", TdJson.Null)
                .num("from_message_id", 0)
                .int("offset", 0)
                .int("limit", 1)
                .obj("filter", tdObject("searchMessagesFilterDocument")),
            allowError = true,
            timeout = 45.seconds,
        )
        if (found.typeName() == "error") return 0
        return found.intOrNull("total_count") ?: 0
    }

    /**
     * Creates a private broadcast channel.
     *
     * `is_channel` must be true: a drive is a channel, and a plain supergroup is rejected later by
     * every ownership check. `location` stays absent - Telegram validates it and answers
     * `ADDRESS_INVALID` for the placeholder coordinates. The description carries the marker the
     * other platforms of this app look for, which is what makes a drive created on Android appear
     * here and the other way round.
     */
    override suspend fun createStorageChannel(label: String): StorageChannel {
        awaitAuthorized()
        val title = driveTitle(label)
        val created = engine.send(
            TdRequestBuilder("createNewSupergroupChat")
                .str("title", title)
                .bool("is_forum", false)
                .bool("is_channel", true)
                .str("description", STORAGE_MARKER)
                .raw("location", TdJson.Null)
                .int("message_auto_delete_time", 0)
                .bool("for_import", false),
            timeout = 90.seconds,
        )
        val chatId = created.longOrNull("id")
            ?: throw TelegramException(-1, "Telegram did not return the new drive")
        SafeLog.d(TAG, "Created drive $chatId")
        return StorageChannel(chatId = chatId, title = title, documentCount = 0)
    }

    override suspend fun renameStorageChannel(chatId: Long, label: String): String {
        val title = driveTitle(label)
        engine.send(
            TdRequestBuilder("setChatTitle").num("chat_id", chatId).str("title", title),
            allowError = true,
        )
        return title
    }

    override suspend fun deleteStorageChannel(chatId: Long) {
        engine.send(
            TdRequestBuilder("deleteChat").num("chat_id", chatId),
            allowError = true,
        )
    }

    override suspend fun chatExists(chatId: Long): Boolean? = try {
        engine.send(TdRequestBuilder("getChat").num("chat_id", chatId), allowError = true)
            .typeName() != "error"
    } catch (_: Throwable) {
        null
    }

    override suspend fun fetchChannelPhoto(chatId: Long): String? {
        val chat = runCatching {
            engine.send(TdRequestBuilder("getChat").num("chat_id", chatId))
        }.getOrNull() ?: return null
        chat.objOrNull("photo")
            ?.objOrNull("small")
            ?.objOrNull("local")
            ?.stringOrNull("path")
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        val fileId = chat.objOrNull("photo")
            ?.objOrNull("small")
            ?.intOrNull("id")
            ?: return null
        return downloadAndWait(fileId, PREVIEW_PRIORITY)
    }

    /**
     * Returns the drive to write into, creating one only when the account really has none.
     *
     * Retried because a freshly signed-in client knows nothing yet: the first searches come back
     * empty and a drive created a moment ago is still propagating. Creating a drive on every miss
     * is what leaves duplicate channels behind, so the discovery gets several attempts first.
     */
    override suspend fun ensureStorageChat(knownChatId: Long?): Long {
        val known = if (knownChatId != null && knownChatId != 0L) knownChatId else null
        if (known != null && isStorageChat(known)) return known
        repeat(DISCOVERY_ATTEMPTS) { attempt ->
            findStorageChat()?.let { return it }
            if (attempt < DISCOVERY_ATTEMPTS - 1) delay(DISCOVERY_RETRY_MS)
        }
        return createStorageChannel(STORAGE_TITLE).chatId
    }

    private suspend fun findStorageChat(): Long? {
        val candidates = LinkedHashSet<Long>()
        collectSearchResults(candidates)
        matchStorageChat(candidates)?.let { return it }
        for (chatList in listOf("chatListMain", "chatListArchive")) {
            loadEveryChat(chatList)
            val listed = engine.send(
                TdRequestBuilder("getChats")
                    .obj("chat_list", tdObject(chatList))
                    .int("limit", CHAT_LIST_LIMIT),
                allowError = true,
            )
            listed.arrayOrNull("chat_ids")?.items?.forEach { id ->
                id.asLong()?.let { candidates.add(it) }
            }
        }
        SafeLog.d(TAG, "Drive scan looked at ${candidates.size} chats")
        return matchStorageChat(candidates) ?: adoptStorageChat(candidates)
    }

    /**
     * The stored id may be outdated or belong to a channel this account cannot write into, so a
     * remembered drive is re-checked before it is trusted.
     */
    private suspend fun isStorageChat(chatId: Long): Boolean = runCatching {
        val chat = engine.send(
            TdRequestBuilder("getChat").num("chat_id", chatId),
            allowError = true,
        )
        if (chat.typeName() == "error") return@runCatching false
        val type = chat.objOrNull("type") ?: return@runCatching false
        if (type.typeName() != "chatTypeSupergroup") return@runCatching false
        if (type.boolOrNull("is_channel") != true) return@runCatching false
        val supergroupId = type.longOrNull("supergroup_id") ?: return@runCatching false
        val full = engine.send(
            TdRequestBuilder("getSupergroupFullInfo").num("supergroup_id", supergroupId),
            allowError = true,
        )
        val description = full.stringOrNull("description").orEmpty()
        if (description.contains(STORAGE_MARKER)) return@runCatching true
        if (!isDriveTitle(chat.stringOrNull("title").orEmpty())) return@runCatching false
        if (!isOwnPrivateChannel(supergroupId)) return@runCatching false
        // Written by an older build of this app that did not stamp its description yet.
        writeMarker(chatId, description)
        true
    }.getOrDefault(false)

    /**
     * Title first so that only a handful of full-info requests are sent; checking every known chat
     * would trip the flood limit.
     */
    private suspend fun matchStorageChat(chatIds: Collection<Long>): Long? {
        val titled = chatIds.mapNotNull { chatId ->
            runCatching {
                val chat = engine.send(
                    TdRequestBuilder("getChat").num("chat_id", chatId),
                    allowError = true,
                )
                if (chat.typeName() == "error") return@runCatching null
                val type = chat.objOrNull("type") ?: return@runCatching null
                if (type.typeName() != "chatTypeSupergroup") return@runCatching null
                if (type.boolOrNull("is_channel") != true) return@runCatching null
                if (!isDriveTitle(chat.stringOrNull("title").orEmpty())) return@runCatching null
                chatId to (type.longOrNull("supergroup_id") ?: return@runCatching null)
            }.getOrNull()
        }
        if (titled.isEmpty()) return null
        SafeLog.d(TAG, "Found ${titled.size} channels named like a drive")

        val marked = titled.filter { (_, supergroupId) -> hasStorageMarker(supergroupId) }
        val usable = marked.ifEmpty {
            titled.filter { (_, supergroupId) -> isOwnPrivateChannel(supergroupId) }
        }
        val chosen = usable.minByOrNull { it.second } ?: return null
        if (marked.isEmpty()) {
            val full = engine.send(
                TdRequestBuilder("getSupergroupFullInfo").num("supergroup_id", chosen.second),
                allowError = true,
            )
            writeMarker(chosen.first, full.stringOrNull("description").orEmpty())
        }
        return chosen.first
    }

    private suspend fun hasStorageMarker(supergroupId: Long): Boolean = runCatching {
        engine.send(
            TdRequestBuilder("getSupergroupFullInfo").num("supergroup_id", supergroupId),
            allowError = true,
        ).stringOrNull("description").orEmpty().contains(STORAGE_MARKER)
    }.getOrDefault(false)

    /** Any own private channel with the drive title is adopted, even without the marker. */
    private suspend fun adoptStorageChat(chatIds: Collection<Long>): Long? {
        for (chatId in chatIds) {
            val adopted = runCatching {
                val chat = engine.send(
                    TdRequestBuilder("getChat").num("chat_id", chatId),
                    allowError = true,
                )
                if (chat.typeName() == "error") return@runCatching null
                if (!isDriveTitle(chat.stringOrNull("title").orEmpty())) return@runCatching null
                val type = chat.objOrNull("type") ?: return@runCatching null
                if (type.typeName() != "chatTypeSupergroup") return@runCatching null
                if (type.boolOrNull("is_channel") != true) return@runCatching null
                val supergroupId = type.longOrNull("supergroup_id") ?: return@runCatching null
                if (!isOwnPrivateChannel(supergroupId)) return@runCatching null
                writeMarker(chatId, "")
                chatId
            }.getOrNull()
            if (adopted != null) return adopted
        }
        return null
    }

    private suspend fun writeMarker(chatId: Long, description: String) {
        if (description.contains(STORAGE_MARKER)) return
        val updated = if (description.isEmpty()) {
            STORAGE_MARKER
        } else {
            description + MARKER_SEPARATOR + STORAGE_MARKER
        }
        engine.send(
            TdRequestBuilder("setChatDescription").num("chat_id", chatId).str("description", updated),
            allowError = true,
        )
        SafeLog.d(TAG, "Stamped drive marker on $chatId")
    }

    private fun driveTitle(label: String): String {
        val trimmed = label.trim()
            .removePrefix(STORAGE_TITLE)
            .trim()
            .take(MAX_LABEL_LENGTH)
        return if (trimmed.isEmpty()) STORAGE_TITLE else "$STORAGE_TITLE $trimmed"
    }

    private fun isDriveTitle(title: String): Boolean =
        title == STORAGE_TITLE || title.startsWith("$STORAGE_TITLE ")

    private suspend fun awaitAuthorized() {
        if (_authState.value == TelegramAuthState.Ready) return
        withTimeoutOrNull(AUTH_WAIT) { authState.first { it == TelegramAuthState.Ready } }
    }

    override suspend fun openChat(chatId: Long) {
        engine.send(
            TdRequestBuilder("openChat").num("chat_id", chatId),
            allowError = true,
        )
    }

    override suspend fun closeChat(chatId: Long) {
        engine.send(
            TdRequestBuilder("closeChat").num("chat_id", chatId),
            allowError = true,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Documents
    // ---------------------------------------------------------------------------------------

    override suspend fun fetchDocuments(
        chatId: Long,
        fromMessageId: Long,
        limit: Int,
    ): RemoteDocumentPage {
        // Search rather than getChatHistory. History answers out of TDLib's local cache, which a
        // session that has just signed in does not have yet - the drive then renders as empty
        // even though the channel is full of files, which reads as "my data is gone". The desktop
        // client searches for the same reason.
        if (fromMessageId == 0L) {
            runCatching { openChat(chatId) }
        }
        var messages = searchDocuments(chatId, fromMessageId, limit)
        var attempt = 0
        while (fromMessageId == 0L && messages.isEmpty() && attempt < HISTORY_ATTEMPTS) {
            // A channel created on another device finishes indexing its messages a few seconds
            // after sign-in. Retrying is cheaper than showing "Empty drive" to somebody whose
            // files are all still there.
            attempt++
            SafeLog.d(TAG, "No messages yet for $chatId (attempt $attempt); retrying")
            delay(HISTORY_RETRY_MS)
            messages = searchDocuments(chatId, fromMessageId, limit)
        }
        val documents = messages.mapNotNull { toRemoteDocument(chatId, it) }
        val oldest = messages.lastOrNull()?.longOrNull("id") ?: 0L
        SafeLog.d(
            TAG,
            "Page from=$fromMessageId messages=${messages.size} mapped=${documents.size} next=$oldest",
        )
        return RemoteDocumentPage(
            documents = documents,
            nextFromMessageId = if (messages.size < limit) 0L else oldest,
        )
    }

    /** One server-side page of document messages; empty on any error rather than throwing. */
    private suspend fun searchDocuments(
        chatId: Long,
        fromMessageId: Long,
        limit: Int,
    ): List<TdJson.Obj> {
        val found = engine.send(
            TdRequestBuilder("searchChatMessages")
                .num("chat_id", chatId)
                // topic_id, sender_id and filter are nullable; the server-side document filter is
                // still worth setting so a text-only channel costs one empty page, not 50.
                .raw("topic_id", TdJson.Null)
                .str("query", "")
                .raw("sender_id", TdJson.Null)
                .num("from_message_id", fromMessageId)
                .int("offset", 0)
                .int("limit", limit)
                .obj("filter", tdObject("searchMessagesFilterDocument")),
            allowError = true,
            timeout = 90.seconds,
        )
        if (found.typeName() == "error") {
            SafeLog.w(TAG, "searchChatMessages failed: " + (found.stringOrNull("message") ?: "?"))
            return emptyList()
        }
        return found.arrayOrNull("messages")?.asObjects() ?: emptyList()
    }

    override suspend fun getDocument(chatId: Long, messageId: Long): RemoteDocument? {
        val message = engine.send(
            TdRequestBuilder("getMessage")
                .num("chat_id", chatId)
                .num("message_id", messageId),
            allowError = true,
        )
        if (message.typeName() == "error") return null
        return toRemoteDocument(chatId, message as TdJson.Obj)
    }

    private fun toRemoteDocument(chatId: Long, message: TdJson.Obj): RemoteDocument? {
        val messageId = message.longOrNull("id") ?: return null
        val content = message.objOrNull("content") ?: return null
        if (content.typeName() != "messageDocument") return null
        val document = content.objOrNull("document") ?: return null
        val file = document.objOrNull("document") ?: return null
        val remote = file.objOrNull("remote") ?: return null

        val remoteFileId = remote.stringOrNull("id") ?: return null
        val uniqueId = remote.stringOrNull("unique_id") ?: remoteFileId
        val caption = content.objOrNull("caption")?.stringOrNull("text") ?: ""

        return RemoteDocument(
            chatId = chatId,
            messageId = messageId,
            remoteFileId = remoteFileId,
            uniqueFileId = uniqueId,
            fileName = document.stringOrNull("file_name") ?: "file",
            mimeType = document.stringOrNull("mime_type") ?: "application/octet-stream",
            sizeBytes = file.longOrNull("size") ?: 0L,
            caption = caption,
            dateSeconds = message.intOrNull("date") ?: 0,
        )
    }

    override suspend fun copyDocument(
        chatId: Long,
        remoteFileId: String,
        fileName: String,
        mimeType: String,
        caption: String,
    ): RemoteDocument {
        val fileId = resolveFileId(remoteFileId)
            ?: throw TelegramException(-1, "Unknown remote file")
        val localPath = downloadAndWait(fileId, STREAM_PRIORITY)
            ?: throw TelegramException(-1, "Could not download $fileName")
        var completed: TelegramUploadEvent.Completed? = null
        uploadDocument(chatId, localPath, fileName, mimeType, caption).collect { event ->
            if (event is TelegramUploadEvent.Completed) completed = event
        }
        return completed?.document ?: throw TelegramException(-1, "Upload produced no document")
    }

    override suspend fun editDocument(
        chatId: Long,
        messageId: Long,
        localPath: String,
        caption: String,
    ): RemoteDocument {
        val current = getDocument(chatId, messageId)
            ?: throw TelegramException(-1, "Message has no document")
        deleteMessages(chatId, listOf(messageId))
        var completed: TelegramUploadEvent.Completed? = null
        uploadDocument(
            chatId = chatId,
            localPath = localPath,
            fileName = current.fileName,
            mimeType = current.mimeType,
            caption = caption,
        ).collect { event ->
            if (event is TelegramUploadEvent.Completed) completed = event
        }
        return completed?.document ?: throw TelegramException(-1, "Replacement upload failed")
    }

    override suspend fun editCaption(chatId: Long, messageId: Long, caption: String) {
        engine.send(
            TdRequestBuilder("editMessageCaption")
                .num("chat_id", chatId)
                .num("message_id", messageId)
                .obj("caption", formattedText(caption))
                // reply_markup is deliberately absent: null there means "leave the keyboard as it
                // is", which is the intent when only the caption changes.
                .bool("show_caption_above_media", false),
            allowError = true,
        )
    }

    override suspend fun deleteMessages(chatId: Long, messageIds: List<Long>) {
        engine.send(
            TdRequestBuilder("deleteMessages")
                .num("chat_id", chatId)
                .nums("message_ids", messageIds)
                .bool("revoke", true),
            allowError = true,
        )
    }

    override suspend fun linkPreview(url: String, withImage: Boolean): LinkMetadata? {
        val response = engine.send(
            // The flat force_/prefer_ flags were replaced by a linkPreviewOptions object; the
            // flat names now name nothing and TDLib ignored them.
            TdRequestBuilder("getLinkPreview")
                .obj("text", formattedText(url))
                .obj(
                    "link_preview_options",
                    tdObject("linkPreviewOptions") { o ->
                        o.bool("is_disabled", false)
                        o.str("url", "")
                        o.bool("force_small_media", !withImage)
                        o.bool("force_large_media", withImage)
                        o.bool("show_above_text", false)
                    },
                ),
            allowError = true,
        )
        if (response.typeName() == "error") return null
        val preview = response.objOrNull("link_preview") ?: return null
        val imagePath = preview.objOrNull("photo")
            ?.objOrNull("photo")
            ?.objOrNull("small")
            ?.intOrNull("id")
            ?.let { downloadAndWait(it, PREVIEW_PRIORITY) }
        return LinkMetadata(
            url = preview.stringOrNull("url") ?: url,
            siteName = preview.stringOrNull("site_name"),
            title = preview.stringOrNull("title"),
            description = preview.objOrNull("description")?.stringOrNull("text"),
            imagePath = imagePath,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Files
    // ---------------------------------------------------------------------------------------

    override suspend fun resolveFile(remoteFileId: String): TelegramFileInfo {
        val fileId = resolveFileId(remoteFileId)
            ?: throw TelegramException(-1, "Unknown remote file")
        return getFileInfo(fileId)
    }

    private suspend fun resolveFileId(remoteFileId: String): Int? {
        val response = engine.send(
            TdRequestBuilder("getRemoteFile")
                .str("remote_file_id", remoteFileId)
                .obj("file_type", tdObject("fileTypeDocument")),
            allowError = true,
        )
        if (response.typeName() == "error") return null
        return response.intOrNull("id")
    }

    override suspend fun getFileInfo(fileId: Int): TelegramFileInfo =
        fileInfoOf(engine.send(TdRequestBuilder("getFile").int("file_id", fileId)) as TdJson.Obj)

    private fun fileInfoOf(file: TdJson.Obj): TelegramFileInfo {
        val local = file.objOrNull("local")
        return TelegramFileInfo(
            fileId = file.intOrNull("id") ?: 0,
            sizeBytes = file.longOrNull("size") ?: 0L,
            localPath = local?.stringOrNull("path")?.takeIf { it.isNotEmpty() },
            isDownloadingCompleted = local?.boolOrNull("is_downloading_completed") ?: false,
            isDownloadingActive = local?.boolOrNull("is_downloading_active") ?: false,
            downloadOffset = local?.longOrNull("download_offset") ?: 0L,
            downloadedPrefixSize = local?.longOrNull("downloaded_prefix_size") ?: 0L,
        )
    }

    override suspend fun requestFileRange(fileId: Int, offset: Long, limit: Long) {
        engine.sendNoReply(
            TdRequestBuilder("downloadFile")
                .int("file_id", fileId)
                .int("priority", STREAM_PRIORITY)
                .num("offset", offset)
                .num("limit", limit)
                .bool("synchronous", false),
        )
    }

    override suspend fun readFilePart(fileId: Int, offset: Long, count: Long): ByteArray {
        val response = engine.send(
            TdRequestBuilder("readFilePart")
                .int("file_id", fileId)
                .num("offset", offset)
                .num("count", count),
            timeout = 60.seconds,
        )
        return response.stringOrNull("data")?.base64Decode() ?: ByteArray(0)
    }

    override suspend fun cancelFileDownload(fileId: Int) {
        engine.send(
            TdRequestBuilder("cancelDownloadFile")
                .int("file_id", fileId)
                .bool("only_if_pending", false),
            allowError = true,
        )
    }

    override suspend fun clearDownloadedFiles() {
        for (fileId in downloadedFileIds.toList()) {
            engine.send(
                TdRequestBuilder("deleteFile")
                    .int("file_id", fileId),
                allowError = true,
            )
        }
        downloadedFileIds.clear()
    }

    override suspend fun deleteLocalCopy(remoteFileId: String) {
        val fileId = resolveFileId(remoteFileId) ?: return
        engine.send(
            TdRequestBuilder("deleteFile")
                .int("file_id", fileId),
            allowError = true,
        )
        downloadedFileIds.remove(fileId)
    }

    override suspend fun fetchThumbnail(chatId: Long, messageId: Long): ByteArray? {
        val message = runCatching {
            engine.send(
                TdRequestBuilder("getMessage")
                    .num("chat_id", chatId)
                    .num("message_id", messageId),
            )
        }.getOrNull() ?: return null
        val photo = message.objOrNull("content")?.objOrNull("photo") ?: return null
        val fileId = photo.objOrNull("smallest")?.intOrNull("id") ?: return null
        val path = downloadAndWait(fileId, PREVIEW_PRIORITY) ?: return null
        return readFile(path)
    }

    private suspend fun downloadAndWait(fileId: Int, priority: Int): String? {
        engine.send(
            TdRequestBuilder("downloadFile")
                .int("file_id", fileId)
                .int("priority", priority)
                .num("offset", 0)
                .num("limit", 0)
                .bool("synchronous", false),
            allowError = true,
        )
        downloadedFileIds.add(fileId)
        var waited = 0L
        while (waited < DOWNLOAD_TIMEOUT_MS) {
            val info = getFileInfo(fileId)
            if (info.isDownloadingCompleted) return info.localPath
            delay(POLL_INTERVAL_MS)
            waited += POLL_INTERVAL_MS
        }
        return null
    }

    // ---------------------------------------------------------------------------------------
    // Flows
    // ---------------------------------------------------------------------------------------

    override fun uploadDocument(
        chatId: Long,
        localPath: String,
        fileName: String,
        mimeType: String,
        caption: String,
        thumbnailPath: String?,
    ): Flow<TelegramUploadEvent> = channelFlow {
        val localFileId = resolveLocalFileId(localPath)
        trySend(TelegramUploadEvent.Started(localFileId.toLong()))

        // `inputMessageDocument.document` is an inputDocument, not an InputFile: it wraps the
        // file together with its thumbnail and the content-type-detection flag. Handing it an
        // inputFileLocal directly is a type mismatch, and TDLib rejects the whole sendMessage -
        // which on the device looked like "upload does nothing". `formattedText.entities` is a
        // required vector and has to be present even when empty.
        val content = tdObject("inputMessageDocument") {
            it.obj(
                "document",
                tdObject("inputDocument") { d ->
                    d.obj("document", tdObject("inputFileLocal") { b -> b.str("path", localPath) })
                    // An inputThumbnail needs width and height; without them the preview is left
                    // out rather than guessed. TDLib makes its own for images and video anyway.
                    d.raw("thumbnail", TdJson.Null)
                    d.bool("disable_content_type_detection", fileName.isEmpty())
                },
            )
            it.obj(
                "caption",
                tdObject("formattedText") { b ->
                    b.str("text", caption)
                    b.raw("entities", TdJson.Arr(emptyList()))
                },
            )
        }
        // TDLib derives the file name and MIME type from the path, so the two arguments are
        // informational; keeping them named here documents what the caller already resolved.
        if (fileName.isNotEmpty()) SafeLog.d(TAG, "Uploading $fileName as $mimeType")

        val watcher = scope.launch {
            fileUpdates.collect { update ->
                val file = update.objOrNull("file") ?: return@collect
                if (file.intOrNull("id") != localFileId) return@collect
                // An outbound transfer reports its byte count on the remote half; the local
                // half only advances when the file is being read back from disk.
                val remoteFile = file.objOrNull("remote") ?: return@collect
                val transmitted = remoteFile.longOrNull("uploaded_size") ?: 0L
                val total = file.longOrNull("size") ?: 0L
                trySend(TelegramUploadEvent.Progress(transmitted, total))
            }
        }

        try {
            val response = engine.send(
                TdRequestBuilder("sendMessage")
                    .num("chat_id", chatId)
                    // topic_id, reply_to and reply_markup are nullable in the schema; the desktop
                    // client passes null for all three. Fabricating a messageTopicThread or a
                    // reply-to id made TDLib validate fields that never should have been set.
                    .raw("topic_id", TdJson.Null)
                    .raw("reply_to", TdJson.Null)
                    .obj("options", defaultSendOptions())
                    .raw("reply_markup", TdJson.Null)
                    .obj("input_message_content", content),
                timeout = UPLOAD_TIMEOUT,
            )
            @Suppress("UNUSED_VARIABLE") val unusedName = fileName
            @Suppress("UNUSED_VARIABLE") val unusedMime = mimeType
            @Suppress("UNUSED_VARIABLE") val unusedThumb = thumbnailPath
            // sendMessage answers with a `message` object itself, not a wrapper around one.
            // Reading only response["message"] therefore always failed, so every upload reported
            // "sendMessage returned no message" even when Telegram stored the file.
            val message = (response as? TdJson.Obj)?.takeIf { it.typeName() == "message" }
                ?: response.objOrNull("message")
                ?: throw TelegramException(-1, "sendMessage returned no message")
            val document = toRemoteDocument(chatId, message)
                ?: throw TelegramException(-1, "sendMessage returned no document")
            trySend(TelegramUploadEvent.Completed(document))
        } finally {
            watcher.cancel()
        }
    }

    override fun downloadDocument(remoteFileId: String): Flow<TelegramDownloadEvent> = channelFlow {
        val fileId = resolveFileId(remoteFileId)
            ?: throw TelegramException(-1, "Unknown remote file")
        engine.send(
            TdRequestBuilder("downloadFile")
                .int("file_id", fileId)
                .int("priority", DOWNLOAD_PRIORITY)
                .num("offset", 0)
                .num("limit", 0)
                .bool("synchronous", false),
            allowError = true,
        )
        downloadedFileIds.add(fileId)
        var lastReported = -1L
        while (true) {
            val info = getFileInfo(fileId)
            if (info.downloadedPrefixSize != lastReported) {
                lastReported = info.downloadedPrefixSize
                trySend(TelegramDownloadEvent.Progress(info.downloadedPrefixSize, info.sizeBytes))
            }
            if (info.isDownloadingCompleted) {
                val path = info.localPath
                    ?: throw TelegramException(-1, "Download finished without a path")
                trySend(TelegramDownloadEvent.Completed(path, info.sizeBytes))
                return@channelFlow
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    override fun fileUpdates(fileId: Int): Flow<TelegramFileInfo> = channelFlow {
        fileUpdates.collect { update ->
            val file = update.objOrNull("file") ?: return@collect
            if (file.intOrNull("id") != fileId) return@collect
            trySend(fileInfoOf(file))
        }
    }

    override fun messageChanges(chatId: Long): Flow<MessageChange> = channelFlow {
        messageUpdates.collect { update ->
            when (update.typeName()) {
                "updateNewMessage" -> {
                    val message = update.objOrNull("message") ?: return@collect
                    if (message.longOrNull("chat_id") != chatId) return@collect
                    message.longOrNull("id")?.let { trySend(MessageChange.Updated(it)) }
                }

                "updateDeleteMessages" -> {
                    if (update.longOrNull("chat_id") != chatId) return@collect
                    val ids = (update.field("message_ids") as? TdJson.Arr)
                        ?.items
                        ?.mapNotNull { it.asLong() }
                        ?: emptyList()
                    if (ids.isNotEmpty()) trySend(MessageChange.Deleted(ids))
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Countries
    // ---------------------------------------------------------------------------------------

    override suspend fun countries(): List<Country> {
        val response = engine.send(TdRequestBuilder("getCountries"), allowError = true)
        if (response.typeName() == "error") return emptyList()
        return response.arrayOrNull("countries")
            ?.asObjects()
            ?.mapNotNull { entry ->
                val code = entry.stringOrNull("country_code") ?: return@mapNotNull null
                val name = entry.stringOrNull("name") ?: return@mapNotNull null
                val calling = entry.stringOrNull("calling_codes")
                    ?.removePrefix("+")
                    ?.takeWhile { it.isDigit() && it != ',' && it != ' ' }
                Country(
                    isoCode = code,
                    name = name,
                    callingCode = calling ?: "",
                )
            }
            ?: emptyList()
    }

    override suspend fun detectedCountryCode(): String? {
        val response = engine.send(TdRequestBuilder("getCountryCode"), allowError = true)
        if (response.typeName() == "error") return null
        return response.stringOrNull("text")?.takeIf { it.isNotEmpty() }
    }

    /**
     * Registers [localPath] with TDLib so progress updates can be filtered by file id.
     *
     * getRemoteFile looks a file up by its *remote* id string, so handing it a local path always
     * produced an error and no id - which is why the upload never reported progress. The request
     * that actually mints a file id for a local path is preliminaryUploadFile; it also starts
     * pushing the bytes early, so the sendMessage that follows has less left to do.
     */
    private suspend fun resolveLocalFileId(localPath: String): Int {
        val response = engine.send(
            TdRequestBuilder("preliminaryUploadFile")
                .obj("file", tdObject("inputFileLocal") { it.str("path", localPath) })
                .obj("file_type", tdObject("fileTypeDocument"))
                .int("priority", UPLOAD_PRIORITY),
            allowError = true,
            timeout = 60.seconds,
        )
        if (response.typeName() == "error") {
            SafeLog.w(
                TAG,
                "preliminaryUploadFile failed: " + (response.stringOrNull("message") ?: "?"),
            )
            return -1
        }
        return response.intOrNull("id") ?: -1
    }

    suspend fun close() {
        engine.close()
    }

    private companion object {
        const val TAG = "TdJsonTelegramClient"

        /** TDLib answers with this when the database on disk was written under another key. */
        const val WRONG_DATABASE_KEY_CODE = 401

        const val HEX_DIGITS = "0123456789abcdef"
        const val BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        /**
         * Grace between closing one TDLib instance and opening the next. close() already waits for
         * authorizationStateClosed, so this only covers the OS dropping the last handle on
         * td.binlog - without it the replacement instance fails with "Can't lock file".
         */
        const val RESTART_SETTLE_MS = 500L

        const val PREVIEW_PRIORITY = 1
        const val DOWNLOAD_PRIORITY = 8
        const val STREAM_PRIORITY = 16
        const val POLL_INTERVAL_MS = 250L
        const val DOWNLOAD_TIMEOUT_MS = 300_000L
        /** Title every drive of this account carries; the app finds drives by it. */
        const val STORAGE_TITLE = "TeleDrive"

        /**
         * Stamped into a drive's description so that the Android, desktop and iOS builds all
         * recognise the same channel as a drive.
         */
        const val STORAGE_MARKER = "#teledrive-storage"

        const val MARKER_SEPARATOR = "\n"

        /** Bookkeeping documents the client stores inside a drive; they are not user files. */
        val INTERNAL_DOCUMENT_NAMES = listOf("teledrive.folders.json", "teledrive.keybackup")

        /** Pages of server search before an empty drive list is reported as truly empty. */
        const val HISTORY_ATTEMPTS = 4
        const val HISTORY_RETRY_MS = 1_200L
        /** Above downloads: an upload the user just started should not queue behind a page fetch. */
        const val UPLOAD_PRIORITY = 32

        const val CHAT_SEARCH_LIMIT = 50
        const val CHAT_LIST_LIMIT = 1_000
        const val CHAT_LIST_PAGE = 100
        const val MAX_CHAT_LIST_PAGES = 50
        const val CHAT_LIST_SETTLE_MS = 150L
        const val DISCOVERY_ATTEMPTS = 8
        const val DISCOVERY_RETRY_MS = 1_500L
        const val MAX_LABEL_LENGTH = 48

        /** How long a drive request waits for the sign-in to finish. */
        val AUTH_WAIT: Duration = 30.seconds
        val UPLOAD_TIMEOUT: Duration = 1800.seconds
    }
}

// -------------------------------------------------------------------------------------------
// TDLib encodes the JSON `bytes` type as a base64 string, so the two directions are needed on
// every platform. They are written out here instead of relying on a platform codec because the
// engine has to work identically on iOS and in the JVM test harness.
// -------------------------------------------------------------------------------------------

internal fun ByteArray.base64Encode(): String {
    if (isEmpty()) return ""
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val out = StringBuilder((size + 2) / 3 * 4)
    var index = 0
    while (index + 3 <= size) {
        val bits = ((this[index].toInt() and 0xFF) shl 16) or
            ((this[index + 1].toInt() and 0xFF) shl 8) or
            (this[index + 2].toInt() and 0xFF)
        out.append(alphabet[(bits ushr 18) and 0x3F])
        out.append(alphabet[(bits ushr 12) and 0x3F])
        out.append(alphabet[(bits ushr 6) and 0x3F])
        out.append(alphabet[bits and 0x3F])
        index += 3
    }
    when (size - index) {
        1 -> {
            val bits = (this[index].toInt() and 0xFF) shl 16
            out.append(alphabet[(bits ushr 18) and 0x3F])
            out.append(alphabet[(bits ushr 12) and 0x3F])
            out.append("==")
        }

        2 -> {
            val bits = ((this[index].toInt() and 0xFF) shl 16) or
                ((this[index + 1].toInt() and 0xFF) shl 8)
            out.append(alphabet[(bits ushr 18) and 0x3F])
            out.append(alphabet[(bits ushr 12) and 0x3F])
            out.append(alphabet[(bits ushr 6) and 0x3F])
            out.append('=')
        }
    }
    return out.toString()
}

internal fun String.base64Decode(): ByteArray {
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val clean = filter { it != '\n' && it != '\r' && it != ' ' && it != '\t' }
    if (clean.isEmpty()) return ByteArray(0)
    val padding = clean.count { it == '=' }
    val out = ByteArray(clean.length / 4 * 3 - padding.coerceAtMost(2))
    var outIndex = 0
    var index = 0
    while (index + 4 <= clean.length) {
        var bits = 0
        for (offset in 0 until 4) {
            val position = alphabet.indexOf(clean[index + offset])
            bits = (bits shl 6) or if (position < 0) 0 else position
        }
        if (outIndex < out.size) out[outIndex++] = ((bits ushr 16) and 0xFF).toByte()
        if (outIndex < out.size) out[outIndex++] = ((bits ushr 8) and 0xFF).toByte()
        if (outIndex < out.size) out[outIndex++] = (bits and 0xFF).toByte()
        index += 4
    }
    return out
}


