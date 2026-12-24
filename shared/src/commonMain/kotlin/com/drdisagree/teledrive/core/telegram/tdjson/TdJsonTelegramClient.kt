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
import com.drdisagree.teledrive.core.telegram.TelegramMediaKind
import com.drdisagree.teledrive.core.telegram.TelegramProxy
import com.drdisagree.teledrive.core.telegram.TelegramProxyType
import com.drdisagree.teledrive.core.telegram.ProxyTestOutcome
import com.drdisagree.teledrive.core.telegram.TelegramUploadEvent
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.domain.model.Country
import com.drdisagree.teledrive.domain.model.LinkMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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

    /** Per-type counts for update kinds this client does not handle; see [onUpdate]. */
    private val unknownUpdateCounts = mutableMapOf<String, Int>()

    /** How many ignored updates have arrived in total; drives the periodic summary line. */
    private var unknownUpdateTotal: Int = 0

    /**
     * Cached answer to "how many bookkeeping documents does this drive hold", per chat and name.
     *
     * That count is subtracted from the drive's badge, and finding it costs a search that can run
     * for tens of seconds on a slow link. It changes only when the client itself writes a folder
     * index or a key backup, so it is dropped on the next successful upload rather than re-asked on
     * every refresh - which is what made opening the drive list feel like waiting for a timeout.
     */
    @kotlin.concurrent.Volatile
    private var internalCountCache: Map<String, Int> = emptyMap()

    /**
     * Every chat TDLib has announced this session, by id: its title and its type name.
     *
     * The drive scan needs a list of the account's chats, and the obvious way to get one -
     * `getChat` per chat - costs a request each: on an account with a thousand chats that is a
     * thousand requests, Telegram answers 420 FLOOD_WAIT part way through, and the scan ends with
     * an empty drive list that is indistinguishable from "my channel was not found". A drive is
     * named with the marker, so the title TDLib already hands over in `updateNewChat` is enough to
     * pick the few chats worth asking about.
     *
     * A whole map is replaced rather than mutated because the receive loop is the only writer and
     * everything else reads: copy-on-write plus `@Volatile` keeps a reader from ever seeing a map
     * that is being modified underneath it.
     */
    @Volatile
    private var chatHeads: Map<Long, ChatHead> = emptyMap()

    private data class ChatHead(val title: String, val typeName: String)

    /**
     * Remote file id -> the numeric id TDLib uses, learned from every message object this session
     * has parsed.
     *
     * `getRemoteFile` has to be asked once per content type and only one of the six answers for
     * the right type: on a slow link that is up to six timeouts before a download can even start.
     * The drive list already carries the answer - the message a row was mapped from names its own
     * file - so keep it here. Copy-on-write plus `@Volatile`, the same shape as [chatHeads].
     */
    @Volatile
    private var fileIdsByRemote: Map<String, Int> = emptyMap()

    private fun rememberFileId(remoteFileId: String, fileId: Int) {
        val current = fileIdsByRemote
        if (current[remoteFileId] == fileId) return
        fileIdsByRemote = current + (remoteFileId to fileId)
    }

    private val startLock = Mutex()
    private var started = false
    private var credentials: TelegramCredentials? = null

    /** Last proxy id handed out by `addProxy`, needed by `pingProxy`. */
    private var lastProxyId: Int? = null

    /** File ids this session has downloaded, so "clear downloads" can delete them one by one. */
    private val downloadedFileIds = LinkedHashSet<Int>()

    /**
     * True once Telegram has actually delivered this account's chat list.
     *
     * `authorizationStateReady` says the account is signed in; it does not say the chats have
     * arrived. Right after sign-in `getChats` answers an empty vector and `loadChats` is still
     * working, so a drive scan run at that moment finds nothing - and the caller answered that by
     * creating a channel, which is how a user ends up with a second, empty drive and their real
     * data apparently gone. Every scan therefore waits for this flag first.
     */
    private var chatListSynced = false

    /** True once TDLib reports the connection ready, so the list is worth asking for. */
    private var connectionReady = false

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
            // Same reason as the wait-for-parameters branch: a launch that still holds a valid
            // session only has to learn the state TDLib already settled on, and the update
            // carrying it may have gone out before this listener was attached.
            startAuthResync()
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

    /** The in-flight state probe; one at a time, see [startAuthResync]. */
    private var authResyncJob: Job? = null

    /**
     * Asks TDLib for its authorization state a few times after the handshake has been (re)driven.
     *
     * The state normally arrives as an update, and an update is only as reliable as the moment it
     * lands: a value replayed from before the listener attached, or one dropped while the engine
     * was rebuilding, leaves this client at Initializing while TDLib is already signed in and
     * serving requests. That is a screen stuck on "starting" over a fully working account - the
     * drive scan keeps succeeding underneath it, which is how it looked on the device.
     */
    private fun startAuthResync() {
        if (authResyncJob?.isActive == true) return
        authResyncJob = scope.launch {
            repeat(AUTH_RESYNC_ATTEMPTS) { attempt ->
                delay(if (attempt == 0) AUTH_RESYNC_FIRST_DELAY else AUTH_RESYNC_DELAY)
                if (authSettled()) return@launch
                val state = runCatching {
                    engine.send(
                        TdRequestBuilder("getAuthorizationState"),
                        timeout = AUTH_RESYNC_TIMEOUT,
                        allowError = true,
                    )
                }.onFailure {
                    SafeLog.w(TAG, "authorization state probe failed", it)
                }.getOrNull() ?: return@repeat
                // The request answers with the state object itself. Hand it to the same handler the
                // update path uses: if the handshake is still waiting for the parameters it sends
                // them (parameterSent makes a repeat harmless), and every other state moves the
                // client forward instead of leaving it at Initializing.
                val stateObject = state as? TdJson.Obj ?: return@repeat
                applyAuthorizationState(stateObject)
            }
        }
    }

    /** False only while the handshake has not produced anything to act on yet. */
    private fun authSettled(): Boolean = when (_authState.value) {
        TelegramAuthState.Uninitialized, TelegramAuthState.Initializing -> false
        else -> true
    }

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

            "updateConnectionState" -> {
                val next = connectionStateOf(update.objOrNull("state")?.typeName())
                _connectionState.value = next
                // Signal only; the list itself is confirmed by asking for it.
                if (next == TelegramConnectionState.READY) connectionReady = true
            }

            "updateFile" -> fileUpdates.tryEmit(update)

            "updateNewChat" -> rememberChat(update.objOrNull("chat"))

            // A drive renamed on another platform has to stay visible here, and the title is the
            // only evidence the scan looks at before spending a request on the chat.
            "updateChatTitle" -> {
                val chatId = update.longOrNull("chat_id")
                val title = update.stringOrNull("title")
                if (chatId != null && title != null) {
                    val known = chatHeads[chatId]
                    chatHeads = chatHeads + (chatId to ChatHead(title, known?.typeName.orEmpty()))
                }
            }

            "updateNewMessage", "updateMessageContent", "updateMessageEdited",
            "updateDeleteMessages", "updateDeleteMessagesByDay",
            -> messageUpdates.tryEmit(update)

            else -> {
                // One line per ignored update is what turned a day of use into 185k lines and 15 MB,
                // with the upload lines that actually mattered buried inside it. Logging the first
                // sighting of each type was still ~35 lines per launch, every launch, because TDLib
                // replays the same banner updates on every connect - so only an occasional summary
                // is written, and only when the volume is worth a line.
                val key = type ?: "<none>"
                val count = (unknownUpdateCounts[key] ?: 0) + 1
                unknownUpdateCounts[key] = count
                unknownUpdateTotal += 1
                if (unknownUpdateTotal % UNKNOWN_UPDATE_SUMMARY_EVERY == 0) {
                    val top = unknownUpdateCounts.entries
                        .sortedByDescending { it.value }
                        .take(3)
                        .joinToString(", ") { it.key + " x" + it.value }
                    SafeLog.d(
                        TAG,
                        "ignored $unknownUpdateTotal update(s) in ${
                            unknownUpdateCounts.size
                        } type(s); most frequent: $top",
                    )
                }
            }
        }
    }

    private suspend fun applyAuthorizationState(state: TdJson.Obj?) {
        if (state == null) return
        val next = when (val type = state.typeName()) {
            "authorizationStateWaitTdlibParameters" -> {
                // A second answer of this kind cannot mean new work: this client instance sent the
                // parameters already, and a fresh instance resets the flag in restartAuthentication
                // / rebuildDatabase. It is a state that was replayed from before the parameters
                // went out, and letting it through drags a signed-in client back to "starting" -
                // the order seen on the device was Ready, then this, then a stalled screen.
                if (parametersSent) {
                    SafeLog.d(TAG, "ignoring a replayed wait-for-parameters state")
                    return
                }
                sendTdlibParameters()
                // The parameters call is answered, but the state that follows it arrives as an
                // update on a channel that is not guaranteed to land - a replay or a drop leaves
                // the UI on "starting" over an account that is already signed in. Ask directly.
                startAuthResync()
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
            // Named in the log because a state this build does not know would otherwise present as
            // the same endless "Initializing" as a genuinely stalled handshake, and the two need
            // different answers.
            else -> {
                SafeLog.w(TAG, "unhandled authorization state: " + state.typeName())
                TelegramAuthState.Initializing
            }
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
        ).requireOk("setAuthenticationEmailAddress")
    }

    override suspend fun submitEmailCode(code: String) {
        engine.send(
            TdRequestBuilder("checkAuthenticationEmailCode")
                .obj("code", tdObject("emailAddressAuthenticationCode") { it.str("code", code) }),
            allowError = true,
        ).requireOk("checkAuthenticationEmailCode")
    }

    override suspend fun submitCode(code: String) {
        engine.send(
            TdRequestBuilder("checkAuthenticationCode").str("code", code),
            allowError = true,
        ).requireOk("checkAuthenticationCode")
    }

    override suspend fun submitPassword(password: String) {
        engine.send(
            TdRequestBuilder("checkAuthenticationPassword").str("password", password),
            allowError = true,
        ).requireOk("checkAuthenticationPassword")
    }

    override suspend fun resendCode() {
        engine.send(
            TdRequestBuilder("resendAuthenticationCode")
                .obj("reason", tdObject("resendCodeReasonUserRequest")),
            allowError = true,
        ).requireOk("resendAuthenticationCode")
    }

    /**
     * Turns the `error` object TDLib answers with into an exception.
     *
     * Every call above passes `allowError = true`, which means a rejected request comes back as an
     * ordinary return value instead of being thrown. Nothing used to look at it, so entering a code
     * Telegram refused (`PHONE_CODE_INVALID`, `PHONE_CODE_EXPIRED`, `FLOOD_WAIT_X`) did exactly
     * nothing visible: the button went back to "继续" and the screen sat on the code prompt forever,
     * which is indistinguishable from a hang. The same silence made the resend button look dead.
     */
    private fun TdJson.requireOk(operation: String) {
        if (typeName() != "error") return
        val objectValue = this as? TdJson.Obj
        val code = objectValue?.intOrNull("code") ?: 0
        val detail = objectValue?.stringOrNull("message") ?: "unknown error"
        throw TelegramException.from(code, "$operation: $detail")
    }

    /**
     * Cancels a transfer by the id the rest of the app uses.
     *
     * The interface only knows numeric file ids, and resolving one is this class's job: a look-up
     * that fails is not worth an error, because the transfer it names is already over.
     */
    override suspend fun cancelDownload(remoteFileId: String) {
        val fileId = runCatching { resolveFileId(remoteFileId) }.getOrNull() ?: return
        downloadedFileIds.remove(fileId)
        cancelFileDownload(fileId)
    }

    override suspend fun logout() {
        engine.send(TdRequestBuilder("logOut"), timeout = 30.seconds, allowError = true)
        // Another account signs in next; its chat list has to be waited for from scratch.
        chatListSynced = false
        connectionReady = false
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

    /**
     * Times one ping through [proxy] and reports why it failed instead of throwing.
     *
     * Separate from [testProxy], which answers "does this route work" and leaves the reply unread -
     * all the older screen needed. A screen that shows a number needs the number, and a screen that
     * shows a reason needs the error text, so this one returns both rather than one or the other.
     *
     * The elapsed wall clock is used in preference to pingProxy's own `seconds` field, which is
     * rounded to whole seconds: a 340 ms proxy would be reported as 0 s, and "0 毫秒" reads as a bug.
     */
    suspend fun measureProxy(proxy: TelegramProxy): ProxyTestOutcome {
        val started = TimeSource.Monotonic.markNow()
        val reply = try {
            engine.send(
                TdRequestBuilder("pingProxy").obj("proxy", proxyObject(proxy)),
                timeout = 60.seconds,
                allowError = true,
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return ProxyTestOutcome(error = proxyFailureText(failure))
        }
        val elapsed = started.elapsedNow().inWholeMilliseconds
        if (reply.typeName() == "error") {
            val code = reply.intOrNull("code") ?: 0
            val message = reply.stringOrNull("message") ?: "unknown error"
            return ProxyTestOutcome(
                code = code,
                error = proxyErrorText(code, message),
                retryAfterSeconds = reply.intOrNull("retry_after"),
            )
        }
        return ProxyTestOutcome(latencyMillis = elapsed)
    }

    /** A thrown failure, phrased so the reason is readable without the stack. */
    private fun proxyFailureText(failure: Exception): String = when (failure) {
        is TelegramException -> proxyErrorText(failure.code, failure.message.orEmpty())
        else -> failure.message ?: failure.toString()
    }

    /**
     * Telegram's wording plus the one thing it leaves implicit: which part of the route failed.
     *
     * The raw message is kept - it is what a searchable support thread contains - and the Chinese
     * prefix only names the usual causes so a user who has never read a TDLib error still knows
     * whether to look at the port, the password or the clock.
     */
    private fun proxyErrorText(code: Int, message: String): String {
        val hint = when {
            code == 429 -> "请求过于频繁，稍后再试"
            code == 401 || message.contains("Unauthorized", ignoreCase = true) -> "服务器拒绝了用户名或密码"
            message.contains("timed out", ignoreCase = true) ||
                message.contains("timeout", ignoreCase = true) -> "连接超时，地址或端口可能不通"
            message.contains("refused", ignoreCase = true) -> "连接被拒绝，端口可能没有服务"
            message.contains("Unable to connect", ignoreCase = true) -> "无法连接到代理服务器"
            message.contains("Wrong", ignoreCase = true) -> "代理参数不被接受"
            else -> "代理不可用"
        }
        return "$hint：$message (code $code)"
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

    /** Records one `chat` object from an update, keeping the title and the type name only. */
    private fun rememberChat(chat: TdJson.Obj?) {
        // Bound to a local first: an elvis-return on the parameter itself proves nothing to the
        // compiler, so every later read of `chat` would still be nullable.
        val source = chat ?: return
        val id = source.longOrNull("id") ?: return
        val title = source.stringOrNull("title") ?: return
        val typeName = source.objOrNull("type")?.typeName().orEmpty()
        chatHeads = chatHeads + (id to ChatHead(title, typeName))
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
    override suspend fun listStorageChannels(
        knownChatIds: List<Long>,
        recountChatIds: Set<Long>?,
    ): List<StorageChannel> {
        awaitAuthorized()

        val remembered = knownChatIds.toSet()
        // The remembered ids get the expensive marker check: that is the only way a drive the
        // user renamed on another platform stays recognised.
        val known = validateCandidates(
            remembered,
            allowNonDriveTitle = true,
            recountChatIds = recountChatIds,
        )
        val knownIds = known.map { it.chatId }.toHashSet()

        val candidates = LinkedHashSet<Long>()
        collectSearchResults(candidates)
        // A drive is a channel the user owns. Telegram hides own channels without a username from
        // the search index for a while after they are created, so the chat lists are needed too.
        for (chatList in listOf("chatListMain", "chatListArchive")) {
            loadEveryChat(chatList)
        }
        // Loading the lists makes TDLib announce every chat as `updateNewChat`, and that update
        // already carries the title. Filtering on the title here costs nothing and is what keeps
        // this from being one `getChat` per chat in the account - the version that did that spent
        // minutes on a 950-chat account and, on a slower day, answered FLOOD_WAIT until the scan
        // gave up with an empty list. A drive created by any TeleDrive build is titled with the
        // marker, so the title alone identifies it.
        // `updateNewChat` arrives on the update loop while this coroutine is awaiting `loadChats`,
        // so a handful can still be in flight. One settle delay lets the queue drain; waiting
        // longer would only postpone the answer for an account that genuinely announced nothing.
        if (chatHeads.isEmpty()) delay(CHAT_LIST_SETTLE_MS)
        val heads = chatHeads
        if (heads.isNotEmpty()) {
            heads.forEach { (chatId, head) ->
                if (head.typeName == "chatTypeSupergroup" && isDriveTitle(head.title)) {
                    candidates.add(chatId)
                }
            }
        } else {
            // Nothing announced yet - a session that has just signed in, where TDLib has only the
            // first page of chats in memory. Ask TDLib for the list itself rather than paging
            // through a chat at a time; the timeout is longer than the default because building
            // the list for a large account took longer than 30 s and every refresh then failed
            // with "Timed out after 30s waiting for getChats".
            for (chatList in listOf("chatListMain", "chatListArchive")) {
                val listed = engine.send(
                    TdRequestBuilder("getChats")
                        .obj("chat_list", tdObject(chatList))
                        .int("limit", CHAT_LIST_LIMIT),
                    allowError = true,
                    timeout = CHAT_LIST_TIMEOUT,
                )
                listed.arrayOrNull("chat_ids")?.items?.forEach { id ->
                    id.asLong()?.let { candidates.add(it) }
                }
            }
        }

        // Discovered chats are only accepted on the drive title. Checking the description of every
        // chat in the account is what breaks discovery for somebody with a few hundred chats: each
        // check is a request, Telegram answers 420 FLOOD_WAIT, every failure is swallowed, and the
        // drive list comes back empty - which reads exactly like "my channel was not found".
        val discovered = validateCandidates(candidates - knownIds, allowNonDriveTitle = false)
        val all = (known + discovered).distinctBy { it.chatId }.sortedByDescending { it.documentCount }
        SafeLog.d(
            TAG,
            "Drives: ${all.size} found (${known.size} remembered, ${
                candidates.size
            } chats scanned)",
        )
        return all
    }

    /** Server search first: it answers before the local chat list has synced after sign in. */
    private suspend fun collectSearchResults(into: MutableSet<Long>) {
        for (type in listOf("searchChatsOnServer", "searchChats")) {
            // One source is allowed to fail. A server search that times out used to throw straight
            // past refreshDrives and be reported as "drive refresh failed", even though the local
            // chat list - already loaded on this device - would have found the same drives.
            val found = runCatching {
                engine.send(
                    TdRequestBuilder(type)
                        .str("query", STORAGE_TITLE)
                        .raw("type_filter", TdJson.Null)
                        .int("limit", CHAT_SEARCH_LIMIT),
                    allowError = true,
                )
            }.getOrElse {
                SafeLog.d(TAG, "$type skipped: " + (it.message ?: it::class.simpleName))
                continue
            }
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
            // A drive shows up in the announced chats (see `rememberChat`) as soon as its page
            // lands, and the chat list is ordered newest first. Once one is there, paging through
            // the rest of a several-hundred-chat account buys nothing - it only floods the update
            // stream and holds the launch on "restoring" while the queue drains.
            if (chatHeads.values.any { isDriveTitle(it.title) }) {
                return
            }
        }
    }

    /**
     * Keeps the chats that really are drives.
     *
     * @param allowNonDriveTitle true for ids the shell remembered from an earlier launch. Such a
     * drive may have been renamed on another platform, and the marker is then the only remaining
     * evidence; a chat the user happens to follow cannot be adopted that way, because it has no
     * marker. Discovered chats are matched on the drive title only, which keeps this from turning
     * into one description request per chat in the account.
     */
    private suspend fun validateCandidates(
        candidates: Set<Long>,
        allowNonDriveTitle: Boolean,
        recountChatIds: Set<Long>? = null,
    ): List<StorageChannel> = candidates.mapNotNull { chatId ->
        runCatching { channelOf(chatId, allowNonDriveTitle, recountChatIds) }
            .onFailure { SafeLog.w(TAG, "channelOf($chatId) threw: " + (it.message ?: it::class.simpleName)) }
            .getOrNull()
    }

    /**
     * Decides whether one chat is a drive.
     *
     * Every rejection is logged with the specific reason it happened. The caller swallows the
     * exception, so a drive that fails one check simply vanished from the list with no trace of
     * which check it was - which is indistinguishable from "the channel was never found". The
     * marker check is the one worth reading for a real drive: it is written into the channel
     * description, and TDLib does not return that description from `getChat`, so a drive whose
     * marker is missing or unreadable fails here and nowhere else.
     */
    private suspend fun channelOf(
        chatId: Long,
        allowNonDriveTitle: Boolean = false,
        recountChatIds: Set<Long>? = null,
    ): StorageChannel? {
        val chat = engine.send(
            TdRequestBuilder("getChat").num("chat_id", chatId),
            allowError = true,
        )
        if (chat.typeName() == "error") {
            SafeLog.d(TAG, "reject $chatId: getChat " + (chat.stringOrNull("message") ?: "failed"))
            return null
        }
        val title = chat.stringOrNull("title") ?: return null
        val type = chat.objOrNull("type")
        if (type == null) {
            SafeLog.d(TAG, "reject $chatId '$title': no type")
            return null
        }
        if (type.typeName() != "chatTypeSupergroup") {
            SafeLog.d(TAG, "reject $chatId '$title': type " + type.typeName())
            return null
        }
        val isChannel = type.boolOrNull("is_channel") ?: false
        if (!isChannel) {
            SafeLog.d(TAG, "reject $chatId '$title': supergroup but not a channel")
            return null
        }
        val supergroupId = type.longOrNull("supergroup_id") ?: return null

        // The title check comes first because it is free: it is already in the answer above, while
        // the marker lives behind a description request. Doing it the other way round spends one
        // request per chat in the account and trips Telegram's flood limit.
        if (allowNonDriveTitle) {
            val marked = hasStorageMarker(supergroupId)
            if (!marked && !isDriveTitle(title)) {
                SafeLog.d(TAG, "reject $chatId '$title': no marker and not a drive title")
                return null
            }
            if (!isOwnPrivateChannel(supergroupId)) {
                SafeLog.d(TAG, "reject $chatId '$title': not an own private channel")
                return null
            }
            if (!marked) writeMarker(chatId, "")
        } else {
            if (!isDriveTitle(title)) {
                SafeLog.d(TAG, "reject $chatId '$title': title is not a drive title")
                return null
            }
            if (!isOwnPrivateChannel(supergroupId)) {
                SafeLog.d(TAG, "reject $chatId '$title': not an own private channel")
                return null
            }
        }
        SafeLog.d(TAG, "accepted drive $chatId '$title'")

        val photo = chat.objOrNull("photo")
            ?.objOrNull("small")
            ?.objOrNull("local")
            ?.stringOrNull("path")
            ?.takeIf { it.isNotEmpty() }
        // A caller that already holds a cached count leaves this id out of recountChatIds; the
        // count then stays -1 so the caller can tell "not measured" from "measured as zero" and
        // keep showing the number it had instead of flashing a 0.
        val counted = when {
            recountChatIds == null -> safeDocumentCount(chatId)
            chatId in recountChatIds -> safeDocumentCount(chatId)
            else -> -1
        }
        return StorageChannel(
            chatId = chatId,
            title = title,
            documentCount = counted,
            photoPath = photo,
        )
    }

    /**
     * Whether a drive is a channel this account created and never published a username on.
     *
     * Three answers, not two. `getSupergroup` fails for a supergroup TDLib has not fetched yet -
     * exactly the state of a session that has just signed in - and answering "not mine" to that
     * threw away real drives: the channel was there, one transient error made it look foreign, and
     * the scan then reported that the account had no drive at all. [Ownership.UNKNOWN] keeps that
     * apart from a definite rejection so the caller can retry instead of concluding.
     */
    private suspend fun ownership(supergroupId: Long): Ownership {
        val supergroup = engine.send(
            TdRequestBuilder("getSupergroup").num("supergroup_id", supergroupId),
            allowError = true,
        )
        if (supergroup.typeName() == "error") {
            val message = supergroup.stringOrNull("message").orEmpty()
            // 404 means TDLib has no such supergroup for this account, which is a real answer.
            val code = supergroup.intOrNull("code")
            if (code == 404 || message.contains("Not Found", ignoreCase = true)) {
                return Ownership.NOT_OWNER
            }
            SafeLog.d(TAG, "getSupergroup($supergroupId) unknown: $message")
            return Ownership.UNKNOWN
        }
        val status = supergroup.objOrNull("status")?.typeName()
        if (status != "chatMemberStatusCreator") return Ownership.NOT_OWNER
        val usernames = supergroup.objOrNull("usernames")
            ?.arrayOrNull("active_usernames")
            ?.items
            .orEmpty()
        return if (usernames.isEmpty()) Ownership.OWNER else Ownership.NOT_OWNER
    }

    /**
     * Retries [ownership] a few times, because a fresh session answers "unknown" for a moment
     * before the supergroup is cached. Only a definite NOT_OWNER is treated as a rejection.
     */
    private suspend fun isOwnPrivateChannel(supergroupId: Long): Boolean =
        when (ownershipWithRetry(supergroupId)) {
            Ownership.OWNER -> true
            // Still unknown after every retry: treat it as ours rather than dropping a drive the
            // user can see in Telegram. A channel that is not theirs is caught by the title rule.
            Ownership.UNKNOWN -> true
            Ownership.NOT_OWNER -> false
        }

    private suspend fun ownershipWithRetry(supergroupId: Long): Ownership {
        var last = Ownership.UNKNOWN
        repeat(OWNERSHIP_ATTEMPTS) { attempt ->
            last = ownership(supergroupId)
            if (last != Ownership.UNKNOWN) return last
            if (attempt < OWNERSHIP_ATTEMPTS - 1) delay(OWNERSHIP_RETRY_MS)
        }
        return last
    }

    /**
     * User files and media only.
     *
     * `getSupergroupFullInfo` carries no message count, so the count comes from
     * `getChatMessageCount`, which answers the total directly instead of making the client page
     * through results. No single filter covers documents, photos, videos and animations, so the
     * totals are added up - counting only documents made a channel full of pictures report zero
     * files. The bookkeeping documents the client stores inside the drive are not user files and
     * are subtracted; they are documents, so they only affect the document total.
     */
    private suspend fun documentCount(chatId: Long): Int {
        var total = 0
        for (filter in COUNT_FILTERS) total += countMessages(chatId, filter)
        if (total == 0) return 0
        var internal = 0
        for (name in INTERNAL_DOCUMENT_NAMES) {
            internal += searchCount(chatId, name)
        }
        return (total - internal).coerceAtLeast(0)
    }

    /**
     * The count for the drive list, which must never cost the drive itself.
     *
     * `documentCount` makes up to five requests with a 45 second timeout each. It runs inside
     * `channelOf`, which its caller wraps in `runCatching` - so a single timeout would throw past
     * the drive and delete it from the list. A drive whose file count cannot be read is still a
     * drive, and still openable; only its badge is missing.
     */
    private suspend fun safeDocumentCount(chatId: Long): Int =
        runCatching { documentCount(chatId) }
            .onFailure { SafeLog.w(TAG, "count of $chatId failed: " + (it.message ?: it::class.simpleName)) }
            .getOrDefault(0)

    /**
     * One `getChatMessageCount` call.
     *
     * `getChatMessageCount` has no query in the 1.8.66 schema, so it can only answer the total for
     * a filter. That is exactly what is needed here: the whole channel is one filter at a time.
     */
    private suspend fun countMessages(chatId: Long, filterType: String): Int {
        val counted = engine.send(
            TdRequestBuilder("getChatMessageCount")
                .num("chat_id", chatId)
                .raw("topic_id", TdJson.Null)
                .obj("filter", tdObject(filterType))
                .bool("return_local", false),
            allowError = true,
            timeout = 45.seconds,
        )
        if (counted.typeName() == "error") {
            SafeLog.w(
                TAG,
                "getChatMessageCount($filterType) failed: " +
                    (counted.stringOrNull("message") ?: "?"),
            )
            return 0
        }
        return counted.intOrNull("count") ?: 0
    }

    /**
     * How many document messages match [query].
     *
     * Only used to subtract the client's bookkeeping documents, which have to be found by name and
     * so cannot use `getChatMessageCount`. A one-result search reports the same total in
     * `total_count` far more cheaply than paging through them.
     */
    private suspend fun searchCount(chatId: Long, query: String): Int {
        val key = chatId.toString() + ":" + query
        internalCountCache[key]?.let { return it }
        val found = runCatching {
            engine.send(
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
                timeout = INTERNAL_COUNT_TIMEOUT,
            )
        }.getOrElse {
            // A timeout here costs one file off the badge, which nobody notices; letting it throw
            // would take the whole drive off the list, which everybody notices.
            SafeLog.d(TAG, "bookkeeping count skipped: " + (it.message ?: it::class.simpleName))
            return 0
        }
        if (found.typeName() == "error") {
            SafeLog.d(TAG, "searchChatMessages failed: " + (found.stringOrNull("message") ?: "?"))
            return 0
        }
        val value = found.intOrNull("total_count") ?: 0
        internalCountCache = internalCountCache + (key to value)
        return value
    }

    /**
     * Creates a private broadcast channel.
     *
     * `is_channel` must be true: a drive is a channel, and a plain supergroup is rejected later by
     * every ownership check. The description carries the marker the other platforms of this app
     * look for, which is what makes a drive created on Android appear here and the other way round.
     *
     * A channel creation carries a chat location, and Telegram validates it: a zero coordinate or
     * an empty address (which is what a null / absent `location` turns into) is answered with
     * `ADDRESS_INVALID`. A real city pair and a non-empty address are accepted, and the address is
     * never shown as the drive's name - the title is.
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
                .obj(
                    "location",
                    tdObject("chatLocation") { chat ->
                        chat.obj(
                            "location",
                            tdObject("location") { point ->
                                point.raw("latitude", TdJson.Num("55.7558"))
                                point.raw("longitude", TdJson.Num("37.6173"))
                                point.num("horizontal_accuracy", 0)
                            },
                        )
                        chat.str("address", "Moscow")
                    },
                )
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
     * The hard case is a launch that finds nothing: "no drive yet" and "the chat list has not
     * arrived" look identical from here, and creating one on the second case is how a user ends up
     * with a duplicate empty drive while their real one sits on the server. So the list is waited
     * for first, and creation is only allowed once that wait has proof the account was scanned.
     */
    override suspend fun ensureStorageChat(knownChatId: Long?): Long {
        // Same gate as the drive list: neither a search nor a chat-list scan means anything before
        // the session is authorised and the chats have arrived.
        awaitAuthorized()
        val known = if (knownChatId != null && knownChatId != 0L) knownChatId else null
        if (known != null) {
            // A chat TDLib has just announced as a TeleDrive-titled channel needs no check: the id
            // came from this account's own drive list and the announcement already carries the
            // type and the title. Without this short-circuit an upload whose target TDLib had not
            // fully loaded fell through to the discovery loop below - three account-wide scans,
            // each waiting on a `getChats` that timed out after 30 s.
            val head = chatHeads[known]
            if (head != null && head.typeName == "chatTypeSupergroup" && isDriveTitle(head.title)) {
                return known
            }
            if (isStorageChat(known)) return known
        }
        repeat(DISCOVERY_ATTEMPTS) { attempt ->
            findStorageChat()?.let { return it }
            if (attempt < DISCOVERY_ATTEMPTS - 1) delay(DISCOVERY_RETRY_MS)
        }
        // Reaching here without a synced list means the scan proved nothing about this account.
        // Creating a channel now would be guessing; one more sync wait is the honest answer, and
        // it is still bounded.
        if (!chatListSynced) {
            SafeLog.w(TAG, "no drive found and the list was never synced; waiting once more")
            awaitChatListSynced()
            findStorageChat()?.let { return it }
            // The wait produced a real list and still no drive: the account genuinely has none.
            if (!chatListSynced) {
                SafeLog.w(TAG, "still unsynced; refusing to create a drive that may already exist")
                // Reported as a network failure rather than an IllegalStateException: the cause
                // really is the sync not arriving, and callers already surface TelegramException
                // as a retryable error instead of crashing the screen.
                throw TelegramException(
                    code = 500,
                    message = "network: Telegram has not delivered this account's chat list yet",
                )
            }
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
                // Same reason as the drive list: a large account takes longer to assemble than the
                // 30 s default, and this call was where every upload's discovery died with
                // "Timed out after 30s waiting for getChats".
                timeout = CHAT_LIST_TIMEOUT,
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

    /**
     * Waits until the account is signed in AND its chat list has arrived.
     *
     * Sign-in and sync are two different things. `authorizationStateReady` is raised as soon as
     * the session is authorised, while the chats are still being fetched in the background: at
     * that instant `getChats` returns an empty vector, `loadChats` answers 404, and any scan of the
     * account concludes "this user has no drive". That is what made the app create a fresh empty
     * channel on every launch instead of finding the existing one.
     *
     * The wait is bounded and never fatal: on timeout the caller proceeds as before, because a
     * slow network must not block sign-in. It only removes the case where the list was known to be
     * incomplete but the result was trusted anyway.
     */
    private suspend fun awaitAuthorized() {
        if (_authState.value != TelegramAuthState.Ready) {
            withTimeoutOrNull(AUTH_WAIT) { authState.first { it == TelegramAuthState.Ready } }
        }
        if (_authState.value != TelegramAuthState.Ready) return
        awaitChatListSynced()
    }

    /**
     * Asks for the chat list until Telegram answers with something, or the budget runs out.
     *
     * A non-empty `getChats` is proof the list is usable. `loadChats` alone is not: it returns Ok
     * while the list is still empty, so polling until it first returns an error is the signal that
     * every page has been delivered. Both are tried, and the flag is only set on real evidence.
     */
    private suspend fun awaitChatListSynced() {
        if (chatListSynced) return
        // The current value matters, not just future updates: a relaunch of an already-authorised
        // session may reach READY before anything subscribes, and `first { }` would then wait the
        // whole timeout for an update that already happened.
        if (!connectionReady && _connectionState.value != TelegramConnectionState.READY) {
            // The connection is what carries the list; waiting on it is cheaper than polling.
            withTimeoutOrNull(CONNECTION_WAIT) {
                connectionState.first { it == TelegramConnectionState.READY }
            }
        }
        // Bounded by attempts, not by a clock: commonMain has no wall-clock now() that would keep
        // this identical on every target, and the poll interval already bounds the real time.
        var previousCount = -1
        var previousAttempt = -1
        repeat(SYNC_ATTEMPTS) { attempt ->
            // loadChats is what advances the download: Ok means another page may follow, and a
            // "not found" error means TDLib has delivered every page it has. That error is the
            // only positive proof of a finished list - an empty getChats alone is also what a
            // brand-new account with no chats at all looks like, and treating that as "not
            // synced" would block it.
            val loaded = engine.send(
                TdRequestBuilder("loadChats")
                    .obj("chat_list", tdObject("chatListMain"))
                    .int("limit", CHAT_LIST_PAGE),
                allowError = true,
            )
            val listed = engine.send(
                TdRequestBuilder("getChats")
                    .obj("chat_list", tdObject("chatListMain"))
                    .int("limit", CHAT_LIST_LIMIT),
                allowError = true,
            )
            val count = listed.arrayOrNull("chat_ids")?.items?.size ?: 0
            // TDLib answers "not found" once the list is exhausted, but it answers the same shape
            // for a rate limit or a server error. Reading every error as "complete" would freeze
            // the scan on an account whose list never arrived, so the code is checked rather than
            // the mere presence of an error.
            if (loaded.typeName() == "error" && isEndOfChatList(loaded)) {
                chatListSynced = true
                SafeLog.d(TAG, "chat list fully loaded with $count chats")
                return
            }
            // Pages stream in asynchronously, so a size that stopped growing is the other proof
            // of a complete list. A single sample cannot show that, hence the second round.
            if (count > 0 && count == previousCount && previousAttempt >= 0 &&
                attempt - previousAttempt >= SYNC_SETTLED_ROUNDS
            ) {
                chatListSynced = true
                SafeLog.d(TAG, "chat list settled with $count chats")
                return
            }
            if (count != previousCount) {
                previousCount = count
                previousAttempt = attempt
            }
            if (attempt < SYNC_ATTEMPTS - 1) delay(SYNC_POLL_MS)
        }
        SafeLog.w(TAG, "chat list did not finish loading; scans will run against a partial list")
    }

    /** TDLib's "the list has no more pages" answer, as opposed to a transient failure. */
    private fun isEndOfChatList(response: TdJson): Boolean {
        val code = response.intOrNull("code")
        if (code == 404) return true
        val message = response.stringOrNull("message").orEmpty()
        return message.contains("Not Found", ignoreCase = true) ||
            message.contains("can't be found", ignoreCase = true) ||
            message.contains("cannot be found", ignoreCase = true)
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
        var found: List<TdJson.Obj>? = searchDocuments(chatId, fromMessageId, limit)
        var attempt = 0
        while (fromMessageId == 0L && found != null && found.isEmpty() && attempt < HISTORY_ATTEMPTS) {
            // A channel created on another device finishes indexing its messages a few seconds
            // after sign-in. Retrying is cheaper than showing "Empty drive" to somebody whose
            // files are all still there.
            attempt++
            SafeLog.d(TAG, "No messages yet for $chatId (attempt $attempt); retrying")
            delay(HISTORY_RETRY_MS)
            found = searchDocuments(chatId, fromMessageId, limit)
        }
        // A search that never answered (the server side of search times out on a slow link) is
        // not the same as an empty channel: the files are all still there. The local history
        // answers at once, so it is what the list falls back to instead of an error card that
        // says nothing about the drive.
        val messages: List<TdJson.Obj> = found ?: run {
            val cached = cachedHistory(chatId, fromMessageId, limit)
            SafeLog.w(TAG, "search timed out for $chatId; local history holds ${cached.size} message(s)")
            if (cached.isEmpty()) {
                // Nothing local either. Say where the user stands instead of leaving the raw
                // "Timed out after 1m 30s waiting for searchChatMessages" on screen.
                throw TelegramException(
                    -1,
                    "Telegram 没有响应（读取驱动器超时）。请稍后下拉重试。",
                )
            }
            cached
        }
        val documents = messages.mapNotNull { toRemoteDocument(chatId, it) }
        val oldest = messages.lastOrNull()?.longOrNull("id") ?: 0L
        SafeLog.d(
            TAG,
            "Page from=$fromMessageId messages=${messages.size} mapped=${documents.size} next=$oldest",
        )
        return RemoteDocumentPage(
            documents = documents,
            // A page that came from the local cache is not proof that the drive ends here: the
            // cursor stays set so the next page (once search answers again) is still asked for.
            nextFromMessageId = if (found != null && messages.size < limit) 0L else oldest,
        )
    }

    /**
     * Reads messages straight out of TDLib's local database, without waiting for the network.
     *
     * Fallback for when the server search stalls: it shows what this device already knows about
     * the drive rather than an error page that implies the files are gone.
     */
    private suspend fun cachedHistory(
        chatId: Long,
        fromMessageId: Long,
        limit: Int,
    ): List<TdJson.Obj> {
        val history = runCatching {
            engine.send(
                TdRequestBuilder("getChatHistory")
                    .num("chat_id", chatId)
                    .num("from_message_id", fromMessageId)
                    .int("offset", 0)
                    .int("limit", limit)
                    .bool("only_local", true),
                allowError = true,
                timeout = CACHED_HISTORY_TIMEOUT,
            )
        }.getOrNull() ?: return emptyList()
        if (history.typeName() == "error") return emptyList()
        return history.arrayOrNull("messages")?.asObjects() ?: emptyList()
    }

    /**
     * One server-side page of document messages; null when the search did not answer.
     *
     * Null is kept apart from an empty list on purpose: the caller has to tell "the drive is
     * empty" from "the search failed", and only the latter is worth a fallback.
     */
    private suspend fun searchDocuments(
        chatId: Long,
        fromMessageId: Long,
        limit: Int,
        filterType: String = HISTORY_FILTER,
    ): List<TdJson.Obj>? {
        val found = runCatching {
            engine.send(
                TdRequestBuilder("searchChatMessages")
                    .num("chat_id", chatId)
                    // topic_id, sender_id and filter are nullable; the filter is set so a channel
                    // that also holds plain text costs one empty page, not 50.
                    .raw("topic_id", TdJson.Null)
                    .str("query", "")
                    .raw("sender_id", TdJson.Null)
                    .num("from_message_id", fromMessageId)
                    .int("offset", 0)
                    .int("limit", limit)
                    .obj("filter", tdObject(filterType)),
                allowError = true,
                timeout = DOCUMENT_SEARCH_TIMEOUT,
            )
        }.getOrElse { error ->
            SafeLog.w(
                TAG,
                "searchChatMessages did not answer: " + (error.message ?: error::class.simpleName),
            )
            return null
        }
        if (found.typeName() == "error") {
            SafeLog.w(TAG, "searchChatMessages failed: " + (found.stringOrNull("message") ?: "?"))
            return null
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

    /**
     * Maps a message to a document, whatever kind of media it carries.
     *
     * Only `messageDocument` used to be read. Once photos and videos started going out as
     * `messagePhoto` and `messageVideo` they would have been sent successfully and then been
     * invisible in the list, so all three content types are read, plus animations (GIFs and
     * short clips sent as media arrive that way).
     */
    private fun toRemoteDocument(chatId: Long, message: TdJson.Obj): RemoteDocument? {
        val messageId = message.longOrNull("id") ?: return null
        val content = message.objOrNull("content") ?: return null
        val caption = content.objOrNull("caption")?.stringOrNull("text") ?: ""

        val (file, fileName, mimeType, mediaKind) = when (content.typeName()) {
            "messageDocument" -> {
                val document = content.objOrNull("document") ?: return null
                val file = document.objOrNull("document") ?: return null
                MediaRef(
                    file = file,
                    name = document.stringOrNull("file_name") ?: "file",
                    mime = document.stringOrNull("mime_type") ?: "application/octet-stream",
                    kind = TelegramMediaKind.DOCUMENT,
                )
            }

            "messagePhoto" -> {
                // A photo is stored as several sizes; the largest one is the original and the
                // only one worth downloading verbatim.
                val photo = content.objOrNull("photo") ?: return null
                val sizes = photo.arrayOrNull("sizes")?.asObjects().orEmpty()
                val largest = sizes.maxByOrNull { it.intOrNull("width") ?: 0 }
                    ?: return null
                val file = largest.objOrNull("photo") ?: return null
                MediaRef(
                    file = file,
                    name = "photo_$messageId.jpg",
                    mime = "image/jpeg",
                    kind = TelegramMediaKind.PHOTO,
                )
            }

            "messageVideo" -> {
                val video = content.objOrNull("video") ?: return null
                val file = video.objOrNull("video") ?: return null
                MediaRef(
                    file = file,
                    name = video.stringOrNull("file_name") ?: "video_$messageId.mp4",
                    mime = video.stringOrNull("mime_type") ?: "video/mp4",
                    kind = TelegramMediaKind.VIDEO,
                )
            }

            "messageAnimation" -> {
                val animation = content.objOrNull("animation") ?: return null
                val file = animation.objOrNull("animation") ?: return null
                MediaRef(
                    file = file,
                    name = animation.stringOrNull("file_name") ?: "animation_$messageId.mp4",
                    mime = animation.stringOrNull("mime_type") ?: "video/mp4",
                    kind = TelegramMediaKind.VIDEO,
                )
            }

            else -> return null
        }

        val remote = file.objOrNull("remote") ?: return null
        val remoteFileId = remote.stringOrNull("id") ?: return null
        val uniqueId = remote.stringOrNull("unique_id") ?: remoteFileId
        // The message knows the numeric file id; remembering it saves the download path from
        // asking `getRemoteFile` (one request per content type) later on.
        file.intOrNull("id")?.let { rememberFileId(remoteFileId, it) }

        return RemoteDocument(
            chatId = chatId,
            messageId = messageId,
            remoteFileId = remoteFileId,
            uniqueFileId = uniqueId,
            fileName = fileName,
            mimeType = mimeType,
            sizeBytes = file.longOrNull("size") ?: 0L,
            caption = caption,
            dateSeconds = message.intOrNull("date") ?: 0,
            mediaKind = mediaKind,
        )
    }

    /** The four facts every media content type carries, so the mapping above stays one shape. */
    private data class MediaRef(
        val file: TdJson.Obj,
        val name: String,
        val mime: String,
        val kind: TelegramMediaKind,
    )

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
        // Every message the list mapped already told us the numeric id. Ask that first: on a slow
        // link `getRemoteFile` can take a whole timeout, and there are six content types to try.
        fileIdsByRemote[remoteFileId]?.let { return it }
        // `getRemoteFile` wants the type the file is expected to have and refuses an identifier
        // that belongs to a different content type. A drive mixes both: an image uploaded from
        // here goes out as messagePhoto while a sealed file goes out as messageDocument, and a
        // lookup that only tried fileTypeDocument answered "Unknown remote file" for every
        // picture. The identifier itself is unique, so the other types are worth one attempt each.
        for (fileType in REMOTE_FILE_TYPES) {
            // One slow attempt must not sink the whole lookup: the next type may answer at once,
            // and an answer that arrives after the timeout is dropped instead of failing the call.
            val response = runCatching {
                engine.send(
                    TdRequestBuilder("getRemoteFile")
                        .str("remote_file_id", remoteFileId)
                        .obj("file_type", tdObject(fileType)),
                    allowError = true,
                    timeout = FILE_LOOKUP_TIMEOUT,
                )
            }.getOrNull() ?: continue
            if (response.typeName() == "error") continue
            response.intOrNull("id")?.let {
                rememberFileId(remoteFileId, it)
                return it
            }
        }
        return null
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

    /**
     * Telegram's own preview for one message, as encoded bytes.
     *
     * Every media kind keeps its preview somewhere different, and there is no `smallest` on a
     * `photo` - a photo only lists `sizes: vector<photoSize>`, each carrying its own `photo:file`.
     * Reading `photo.smallest` therefore always answered null and no row ever had a preview.
     *
     * The favourite is the smallest size that is still at least [THUMBNAIL_MIN_EDGE] across: the
     * tiny first entry is a few pixels wide and looks like a colour wash once a row scales it up,
     * while the largest entry is the original photo and downloading it just to draw 56pt would
     * pull megabytes. Videos, animations and documents carry a `thumbnail` field instead, whose
     * own `file` is the JPEG frame Telegram generated.
     */
    override suspend fun fetchThumbnail(chatId: Long, messageId: Long): ByteArray? {
        val message = runCatching {
            engine.send(
                TdRequestBuilder("getMessage")
                    .num("chat_id", chatId)
                    .num("message_id", messageId),
            )
        }.getOrNull() ?: return null
        val content = message.objOrNull("content") ?: return null

        // Each branch yields a `file` object, which is the only shape that carries `id`.
        val fileId = when (content.typeName()) {
            "messagePhoto" -> {
                val sizes = content.objOrNull("photo")
                    ?.arrayOrNull("sizes")
                    ?.asObjects()
                    .orEmpty()
                val preferred = sizes
                    .filter { (it.intOrNull("width") ?: 0) >= THUMBNAIL_MIN_EDGE }
                    .minByOrNull { it.intOrNull("width") ?: Int.MAX_VALUE }
                    ?: sizes.minByOrNull { it.intOrNull("width") ?: Int.MAX_VALUE }
                preferred?.objOrNull("photo")
            }

            // Each of these nests the preview one level down, next to the full `file`.
            "messageVideo" -> content.objOrNull("video")?.objOrNull("thumbnail")?.objOrNull("file")
            "messageAnimation" -> content.objOrNull("animation")?.objOrNull("thumbnail")?.objOrNull("file")
            "messageDocument" -> content.objOrNull("document")?.objOrNull("thumbnail")?.objOrNull("file")

            else -> null
        }?.intOrNull("id") ?: return null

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
    ): Flow<TelegramUploadEvent> = uploadMedia(
        chatId = chatId,
        localPath = localPath,
        fileName = fileName,
        mimeType = mimeType,
        caption = caption,
        kind = TelegramMediaKind.DOCUMENT,
        thumbnailPath = thumbnailPath,
    )

    override fun uploadMedia(
        chatId: Long,
        localPath: String,
        fileName: String,
        mimeType: String,
        caption: String,
        kind: TelegramMediaKind,
        width: Int,
        height: Int,
        durationSeconds: Int,
        thumbnailPath: String?,
    ): Flow<TelegramUploadEvent> = channelFlow {
        val localFileId = resolveLocalFileId(localPath)
        trySend(TelegramUploadEvent.Started(localFileId.toLong()))

        // Every InputMessageContent variant is a different constructor, and TDLib rejects a
        // mismatched one outright instead of falling back to a document. The three shapes below
        // are taken from the 1.8.66 schema:
        //
        //   inputMessageDocument  document:inputDocument caption:formattedText
        //   inputMessagePhoto     photo:inputPhoto caption show_caption_above_media
        //                         self_destruct_type has_spoiler
        //   inputMessageVideo     video:inputVideo caption show_caption_above_media
        //                         self_destruct_type has_spoiler
        //
        // and each nested type has its own required vectors. `formattedText.entities` and both
        // `added_sticker_file_ids` vectors have to be present even when empty; omitting them made
        // TDLib answer "Parameters aren't specified" for the whole send.
        val content = when (kind) {
            TelegramMediaKind.PHOTO -> tdObject("inputMessagePhoto") {
                it.obj(
                    "photo",
                    tdObject("inputPhoto") { p ->
                        p.obj("photo", tdObject("inputFileLocal") { b -> b.str("path", localPath) })
                        // A thumbnail is only delivered in secret chats and TDLib derives a
                        // better one from the image itself.
                        p.raw("thumbnail", TdJson.Null)
                        // Live photos carry a video half; this path has none.
                        p.raw("video", TdJson.Null)
                        p.raw("added_sticker_file_ids", TdJson.Arr(emptyList()))
                        // Zero means "unknown": the server measures the image and fills these in.
                        p.int("width", width.coerceAtLeast(0))
                        p.int("height", height.coerceAtLeast(0))
                    },
                )
                it.obj("caption", formattedText(caption))
                it.bool("show_caption_above_media", false)
                it.raw("self_destruct_type", TdJson.Null)
                it.bool("has_spoiler", false)
            }

            TelegramMediaKind.VIDEO -> tdObject("inputMessageVideo") {
                it.obj(
                    "video",
                    tdObject("inputVideo") { v ->
                        v.obj("video", tdObject("inputFileLocal") { b -> b.str("path", localPath) })
                        v.raw("thumbnail", TdJson.Null)
                        v.raw("cover", TdJson.Null)
                        v.int("start_timestamp", 0)
                        v.raw("added_sticker_file_ids", TdJson.Arr(emptyList()))
                        v.int("duration", durationSeconds.coerceAtLeast(0))
                        v.int("width", width.coerceAtLeast(0))
                        v.int("height", height.coerceAtLeast(0))
                        // Streaming is what makes the file play before it has finished
                        // downloading, which is the whole point of sending it as a video.
                        v.bool("supports_streaming", true)
                    },
                )
                it.obj("caption", formattedText(caption))
                it.bool("show_caption_above_media", false)
                it.raw("self_destruct_type", TdJson.Null)
                it.bool("has_spoiler", false)
            }

            TelegramMediaKind.DOCUMENT -> tdObject("inputMessageDocument") {
                it.obj(
                    "document",
                    tdObject("inputDocument") { d ->
                        d.obj("document", tdObject("inputFileLocal") { b -> b.str("path", localPath) })
                        // An inputThumbnail needs width and height; without them the preview is
                        // left out rather than guessed. TDLib makes its own for images and video.
                        d.raw("thumbnail", TdJson.Null)
                        d.bool("disable_content_type_detection", fileName.isEmpty())
                    },
                )
                it.obj("caption", formattedText(caption))
            }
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
                ?: run {
                    // A message that arrives but cannot be read back is the confusing case: the
                    // channel already shows the file, yet the app has nothing to insert. Naming the
                    // content type is what separates "sent as something else" from "sent empty".
                    SafeLog.w(
                        TAG,
                        "sendMessage answered message=${message.typeName()} " +
                            "content=${message.objOrNull("content")?.typeName() ?: "<none>"} " +
                            "captionLen=${caption.length} kind=$kind; unable to read it back",
                    )
                    throw TelegramException(-1, "sendMessage returned no document")
                }
            // sendMessage only proves the message exists locally; TDLib keeps pushing the bytes
            // afterwards, and until it does the document carries an empty remote id. Both facts
            // matter. Emitting Completed here is what let a caller delete the source - for a sealed
            // upload the only copy - out from under the transfer, and storing the empty id is what
            // makes the resulting row undownloadable.
            val settled = awaitUploadSettled(chatId, message)
            val finalDocument = settled ?: document
            // The chat just gained a message, so any cached "how many bookkeeping documents" answer
            // was taken against a different chat. Dropping the whole map is cheaper to reason about
            // than tracking which names an upload could have added.
            internalCountCache = emptyMap()
            trySend(
                TelegramUploadEvent.Completed(finalDocument, uploadedConfirmed = settled != null),
            )
        } finally {
            watcher.cancel()
        }
    }

    /**
     * Waits until the sent message carries a server-side file id, re-reading it until it does.
     *
     * The signal is the remote id rather than a byte count. TDLib mints that id only once the
     * payload is on the server, it is the value the rest of the app needs anyway, and the message
     * object is the one thing that certainly refers to this transfer: `preliminaryUploadFile`
     * answers with a different file object for the same path, whose progress says nothing about
     * whether this message ever received its content.
     *
     * Polled rather than collected from [fileUpdates]: a terminal update can be delivered before a
     * collector subscribes, and a missed event would hang the upload forever. Null means "not
     * confirmed", which a caller must read as "keep the source", never as "delete it".
     */
    private suspend fun awaitUploadSettled(chatId: Long, message: TdJson.Obj): RemoteDocument? {
        val messageId = message.longOrNull("id") ?: return null
        var elapsed = 0L
        var announced = false
        while (elapsed <= UPLOAD_TIMEOUT.inWholeMilliseconds) {
            val fresh = fetchMessage(chatId, messageId)
            if (fresh != null) {
                val document = toRemoteDocument(chatId, fresh)
                if (document != null && document.remoteFileId.isNotEmpty()) return document
            }
            if (!announced && elapsed >= UPLOAD_SLOW_NOTICE_MS) {
                announced = true
                SafeLog.d(TAG, "upload still in flight after ${elapsed / 1000}s (message=$messageId)")
            }
            delay(UPLOAD_POLL_MS)
            elapsed += UPLOAD_POLL_MS
        }
        SafeLog.w(TAG, "upload unconfirmed after ${elapsed / 1000}s (message=$messageId)")
        return null
    }

    /** One `getMessage` round trip; null on any error, because every caller has a fallback. */
    private suspend fun fetchMessage(chatId: Long, messageId: Long): TdJson.Obj? {
        val response = runCatching {
            engine.send(
                TdRequestBuilder("getMessage")
                    .num("chat_id", chatId)
                    .num("message_id", messageId),
                allowError = true,
                timeout = 30.seconds,
            )
        }.getOrNull() ?: return null
        val message = response as? TdJson.Obj ?: return null
        return message.takeIf { it.typeName() == "message" }
    }

    override fun downloadDocument(remoteFileId: String): Flow<TelegramDownloadEvent> = channelFlow {
        val fileId = resolveFileId(remoteFileId)
            ?: throw TelegramException(-1, "Unknown remote file")
        // `updateFile` is the live signal TDLib pushes while a transfer runs; the poller is only a
        // safety net for an update that was never pushed. Subscribe before the request and keep the
        // subscription for the whole transfer: the old loop re-created its collector every 1.5 s,
        // and an update that landed while none was attached - the shared flow keeps no replay - was
        // lost for good.
        val events = Channel<TelegramFileInfo>(Channel.UNLIMITED)
        val updateJob = launch { fileUpdates(fileId).collect { events.send(it) } }
        val pollJob = launch {
            while (isActive) {
                delay(PROGRESS_POLL_MS)
                pollFileInfo(fileId)?.let { events.trySend(it) }
            }
        }
        try {
            // A slow answer to `downloadFile` is not a refusal: TDLib may have accepted the
            // transfer and its updates arrive on their own. Only an explicit error stops it here.
            val accepted = runCatching {
                engine.send(
                    TdRequestBuilder("downloadFile")
                        .int("file_id", fileId)
                        .int("priority", DOWNLOAD_PRIORITY)
                        .num("offset", 0)
                        .num("limit", 0)
                        .bool("synchronous", false),
                    allowError = true,
                )
            }.getOrNull()
            if (accepted != null && accepted.typeName() == "error") {
                SafeLog.w(TAG, "downloadFile rejected for $remoteFileId: $accepted")
                throw TelegramException(
                    (accepted as? TdJson.Obj)?.intOrNull("code") ?: -1,
                    (accepted as? TdJson.Obj)?.stringOrNull("message") ?: "Download refused",
                )
            }
            downloadedFileIds.add(fileId)
            var lastReported = -1L
            while (true) {
                val info = events.receive()
                if (info.downloadedPrefixSize > lastReported) {
                    lastReported = info.downloadedPrefixSize
                    trySend(TelegramDownloadEvent.Progress(info.downloadedPrefixSize, info.sizeBytes))
                }
                if (info.isDownloadingCompleted) {
                    val path = info.localPath
                        ?: throw TelegramException(-1, "Download finished without a path")
                    trySend(TelegramDownloadEvent.Completed(path, info.sizeBytes))
                    break
                }
            }
        } finally {
            updateJob.cancel()
            pollJob.cancel()
        }
    }

    /** A `getFile` round trip that returns null instead of failing the transfer when it is slow. */
    private suspend fun pollFileInfo(fileId: Int): TelegramFileInfo? {
        val response = runCatching {
            engine.send(
                TdRequestBuilder("getFile").int("file_id", fileId),
                allowError = true,
            )
        }.getOrNull() ?: return null
        val file = response as? TdJson.Obj ?: return null
        return file.takeIf { it.typeName() == "file" }?.let(::fileInfoOf)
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

        /**
         * Content types tried by [resolveFileId], in the order the app's own uploads produce them:
         * documents first (every sealed and non-media file), then media.
         */
        val REMOTE_FILE_TYPES = listOf(
            "fileTypeDocument",
            "fileTypePhoto",
            "fileTypeVideo",
            "fileTypeAnimation",
            "fileTypeVoiceNote",
            "fileTypeAudio"
        )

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

        /** How often the download poller asks TDLib for the file state, as a safety net for a
         * missed `updateFile`. */
        const val PROGRESS_POLL_MS = 2_000L

        /** How long one `getRemoteFile` attempt may wait before the next content type is tried. */
        val FILE_LOOKUP_TIMEOUT = 10.seconds

        const val DOWNLOAD_TIMEOUT_MS = 300_000L

        /** How often an upload is re-read while waiting for the server to take the payload. */
        const val UPLOAD_POLL_MS = 1_000L

        /** One log line per this many occurrences of an unhandled update type. */
        const val UNKNOWN_UPDATE_SUMMARY_EVERY = 500

        /**
         * How long a bookkeeping-document search may take before the subtraction is skipped.
         *
         * Shorter than the general request timeout on purpose: this number only trims a badge by a
         * file or two, and spending 45 seconds on it per name and per refresh is what turned the
         * drive list into a stall. A slightly high count is a much smaller lie than a frozen screen.
         */
        val INTERNAL_COUNT_TIMEOUT = 12.seconds

        /**
         * When to say, once, that an upload is still running.
         *
         * A stuck transfer and a genuinely slow one look identical from here, so the wait itself is
         * bounded by [UPLOAD_TIMEOUT] rather than by byte movement; this only leaves a timestamped
         * line for the next reader of the log.
         */
        const val UPLOAD_SLOW_NOTICE_MS = 60_000L

        /**
         * Smallest acceptable preview edge, in pixels.
         *
         * A row draws the preview at 56pt, so on a 3x phone that is ~168px. Telegram's first
         * photo size is typically 90px wide - visibly soft once scaled up - while the next size is
         * usually around 320px and only a few kilobytes.
         */
        const val THUMBNAIL_MIN_EDGE = 160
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

        /**
         * How long one page of `searchChatMessages` may take before the local history is used
         * instead. Ninety seconds was the old value and it was long enough for the whole screen
         * to sit on an error card that read "Timed out after 1m 30s"; the server answers a page
         * in a second or two when the link is healthy, so waiting that long wrote off a drive
         * over what is usually a transient stall.
         */
        val DOCUMENT_SEARCH_TIMEOUT = 30.seconds
        val CACHED_HISTORY_TIMEOUT = 8.seconds
        /**
         * The drive holds files, photos and videos, and TDLib 1.8.66 has no filter covering all
         * three: `searchMessagesFilterPhotoAndVideo` excludes documents and
         * `searchMessagesFilterDocument` excludes the rest. An unfiltered search is the only
         * single query that returns everything, and the message mapper drops whatever is not
         * media, so text in a channel costs one page of parsing and nothing else.
         */
        const val HISTORY_FILTER = "searchMessagesFilterEmpty"

        /** Photo and video share a filter; documents and animations need one query each. */
        val COUNT_FILTERS = listOf(
            "searchMessagesFilterDocument",
            "searchMessagesFilterPhotoAndVideo",
            "searchMessagesFilterAnimation",
        )

        /** Above downloads: an upload the user just started should not queue behind a page fetch. */
        const val UPLOAD_PRIORITY = 32

        const val CHAT_SEARCH_LIMIT = 50
        const val CHAT_LIST_LIMIT = 1_000
        const val CHAT_LIST_PAGE = 100
        const val MAX_CHAT_LIST_PAGES = 50
        const val CHAT_LIST_SETTLE_MS = 150L

        /**
         * How long `getChats` may take on a large account.
         *
         * The engine's default is 30 s, which a thousand-chat account exceeded while TDLib was
         * still assembling the list; every refresh then failed, the drive list stayed on whatever
         * was cached, and the app looked hung at startup.
         */
        val CHAT_LIST_TIMEOUT: Duration = 120.seconds

        const val DISCOVERY_ATTEMPTS = 8
        const val DISCOVERY_RETRY_MS = 1_500L
        const val MAX_LABEL_LENGTH = 48

        /** How long a drive request waits for the sign-in to finish. */
        val AUTH_WAIT: Duration = 30.seconds

        /** How many times the sign-in handshake re-reads the state before it believes it. */
        const val AUTH_RESYNC_ATTEMPTS = 20

        /** First probe runs almost at once; TDLib answers the parameters call immediately. */
        val AUTH_RESYNC_FIRST_DELAY: Duration = 500.milliseconds

        /** Later probes back off to this interval, which covers a slow first sync after launch. */
        val AUTH_RESYNC_DELAY: Duration = 2.seconds

        val AUTH_RESYNC_TIMEOUT: Duration = 5.seconds
        val UPLOAD_TIMEOUT: Duration = 1800.seconds

        /**
         * How long sign-in may take before the chat list is considered synced anyway.
         *
         * A freshly authorised session answers `getChats` with an empty vector while the server
         * still streams the account's chats. Treating that empty answer as fact is what made the
         * app create a second, empty drive on every launch, so scans wait for real content first.
         */
        val SYNC_WAIT: Duration = 20.seconds

        /** Attempts and spacing of the `getChats` / `loadChats` poll above. */
        const val SYNC_ATTEMPTS = 20
        const val SYNC_POLL_MS = 1_000L

        /**
         * How long to wait for the data connection before polling the chat list anyway.
         *
         * Separate from [SYNC_WAIT] so the two waits cannot add up to a minute of silence: the
         * connection either arrives quickly or the poll loop finds out on its own.
         */
        val CONNECTION_WAIT: Duration = 10.seconds

        /**
         * How many consecutive polls must report the same chat count before it is trusted.
         *
         * `loadChats` keeps answering Ok while pages are being delivered, so a drive sitting on a
         * later page would look absent on the first non-empty answer. An unchanged count between
         * two polls is the evidence that delivery has stopped.
         */
        const val SYNC_SETTLED_ROUNDS = 2

        /**
         * Retries for `getSupergroup` before an unrepresentable answer is taken as fact.
         *
         * A session seconds old has not cached the account's supergroups, so the first call lands
         * on a 404 that means "not fetched yet", not "not yours".
         */
        const val OWNERSHIP_ATTEMPTS = 3
        const val OWNERSHIP_RETRY_MS = 700L
    }

    /** Whether this account owns a channel; UNKNOWN is "TDLib has not told us yet". */
    private enum class Ownership { OWNER, NOT_OWNER, UNKNOWN }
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
