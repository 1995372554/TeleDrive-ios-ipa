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

    override suspend fun restartAuthentication() {
        engine.send(TdRequestBuilder("destroy"), timeout = 20.seconds, allowError = true)
        _authState.value = TelegramAuthState.Uninitialized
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
        o.obj(
            "suggested_post_info",
            tdObject("inputSuggestedPostInfo") { s ->
                s.num("send_date", 0)
            },
        )
        o.bool("disable_notification", false)
        o.bool("from_background", false)
        o.bool("protect_content", false)
        o.bool("allow_paid_broadcast", false)
        o.num("paid_message_star_count", 0)
        o.bool("update_order_of_installed_sticker_sets", false)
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

    override suspend fun listStorageChannels(knownChatIds: List<Long>): List<StorageChannel> =
        knownChatIds.mapNotNull { chatId -> runCatching { storageChannel(chatId) }.getOrNull() }

    private suspend fun storageChannel(chatId: Long): StorageChannel {
        val chat = engine.send(TdRequestBuilder("getChat").num("chat_id", chatId))
        val title = chat.stringOrNull("title") ?: ""
        val supergroupId = chat.objOrNull("type")?.longOrNull("supergroup_id")
        val count = if (supergroupId != null) {
            engine.send(
                TdRequestBuilder("getSupergroupFullInfo")
                    .num("supergroup_id", supergroupId),
                allowError = true,
            ).intOrNull("message_count") ?: 0
        } else {
            0
        }
        return StorageChannel(chatId = chatId, title = title, documentCount = count)
    }

    override suspend fun createStorageChannel(label: String): StorageChannel {
        val created = engine.send(
            TdRequestBuilder("createNewSupergroupChat")
                .str("title", label)
                .bool("is_forum", false)
                .bool("is_channel", false)
                .str("description", "")
                // A storage channel is not tied to a place. TDLib still declares the field, and a
                // null chatLocation is a null `location` inside it, so give it the origin.
                .obj(
                    "location",
                    tdObject("chatLocation") { l ->
                        l.obj(
                            "location",
                            tdObject("location") { loc ->
                                loc.num("latitude", 0)
                                loc.num("longitude", 0)
                                loc.num("horizontal_accuracy", 0)
                            },
                        )
                        l.str("address", "")
                    },
                )
                .int("message_auto_delete_time", 0)
                .bool("for_import", false),
            timeout = 90.seconds,
        )
        val chatId = created.longOrNull("id")
            ?: throw TelegramException(-1, "createNewSupergroupChat returned no chat id")
        return StorageChannel(chatId = chatId, title = label, documentCount = 0)
    }

    override suspend fun renameStorageChannel(chatId: Long, label: String): String {
        engine.send(
            TdRequestBuilder("setChatTitle").num("chat_id", chatId).str("title", label),
            allowError = true,
        )
        return label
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
        val fileId = chat.objOrNull("photo")
            ?.objOrNull("small")
            ?.intOrNull("id")
            ?: return null
        return downloadAndWait(fileId, PREVIEW_PRIORITY)
    }

    override suspend fun ensureStorageChat(knownChatId: Long?): Long {
        if (knownChatId != null && knownChatId != 0L && chatExists(knownChatId) == true) {
            return knownChatId
        }
        return createStorageChannel(DEFAULT_CHANNEL_TITLE).chatId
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
        val response = engine.send(
            TdRequestBuilder("getChatHistory")
                .num("chat_id", chatId)
                .num("from_message_id", fromMessageId)
                .int("offset", 0)
                .int("limit", limit)
                .bool("only_local", false),
            timeout = 90.seconds,
        )
        val messages = response.arrayOrNull("messages")?.asObjects() ?: emptyList()
        val documents = messages.mapNotNull { toRemoteDocument(chatId, it) }
        val next = messages.lastOrNull()?.longOrNull("id") ?: 0L
        return RemoteDocumentPage(
            documents = documents,
            nextFromMessageId = if (messages.size < limit) 0L else next,
        )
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

        val content = tdObject("inputMessageDocument") {
            it.obj("document", tdObject("inputFileLocal") { b -> b.str("path", localPath) })
            it.obj("caption", tdObject("formattedText") { b -> b.str("text", caption) })
            it.bool("disable_content_type_detection", false)
        }

        val watcher = scope.launch {
            fileUpdates.collect { update ->
                val file = update.objOrNull("file") ?: return@collect
                if (file.intOrNull("id") != localFileId) return@collect
                val local = file.objOrNull("local") ?: return@collect
                val transmitted = local.longOrNull("downloaded_prefix_size") ?: 0L
                val total = file.longOrNull("size") ?: 0L
                trySend(TelegramUploadEvent.Progress(transmitted, total))
            }
        }

        try {
            val response = engine.send(
                TdRequestBuilder("sendMessage")
                    .num("chat_id", chatId)
                    // Every one of these is read unconditionally by TDLib. `message_thread_id 0`
                    // is its own spelling for "the chat itself", and message id 0 for reply_to
                    // means "not a reply"; both used to arrive as null pointers.
                    .obj(
                        "topic_id",
                        tdObject("messageTopicThread") { t -> t.num("message_thread_id", 0) },
                    )
                    .obj(
                        "reply_to",
                        tdObject("inputMessageReplyToMessage") { r ->
                            r.num("message_id", 0)
                            r.int("checklist_task_id", 0)
                            r.str("poll_option_id", "")
                        },
                    )
                    .obj("options", defaultSendOptions())
                    // No reply_markup: null is the documented "no keyboard" value here.
                    .obj("input_message_content", content),
                timeout = UPLOAD_TIMEOUT,
            )
            @Suppress("UNUSED_VARIABLE") val unusedName = fileName
            @Suppress("UNUSED_VARIABLE") val unusedMime = mimeType
            @Suppress("UNUSED_VARIABLE") val unusedThumb = thumbnailPath
            val message = response.objOrNull("message")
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

    /** Registers [localPath] with TDLib so progress updates can be filtered by file id. */
    private suspend fun resolveLocalFileId(localPath: String): Int {
        val response = engine.send(
            TdRequestBuilder("getRemoteFile")
                .str("remote_file_id", localPath)
                .obj("file_type", tdObject("fileTypeNone")),
            allowError = true,
            timeout = 10.seconds,
        )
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
        const val PREVIEW_PRIORITY = 1
        const val DOWNLOAD_PRIORITY = 8
        const val STREAM_PRIORITY = 16
        const val POLL_INTERVAL_MS = 250L
        const val DOWNLOAD_TIMEOUT_MS = 300_000L
        const val DEFAULT_CHANNEL_TITLE = "TeleDrive"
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
