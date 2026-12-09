package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.crypto.RootKeyCredentialCipher
import com.drdisagree.teledrive.core.crypto.RootKeyTdlibDatabaseKeyProvider
import com.drdisagree.teledrive.core.files.DatabaseWiper
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.StorageChannel
import com.drdisagree.teledrive.core.telegram.TelegramAuthState
import com.drdisagree.teledrive.core.telegram.TelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramConnectionState
import com.drdisagree.teledrive.core.telegram.TelegramCredentials
import com.drdisagree.teledrive.core.telegram.TelegramDownloadEvent
import com.drdisagree.teledrive.core.telegram.TelegramMediaKind
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.core.telegram.tdjson.CInteropTdJsonTransport
import com.drdisagree.teledrive.core.telegram.tdjson.TdJsonTelegramClient
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The single type the SwiftUI shell talks to.
 *
 * Kotlin/Native exports suspend functions to Objective-C as completion-handler methods. That is
 * workable but reads badly in Swift, so every such call is funnelled through here: the shell gets
 * plain callbacks and observable snapshots, and never touches `KotlinUnit`, `AppResult`, or a
 * generic type that Objective-C cannot express.
 *
 * [rootKey] comes from the Keychain and is read once by Swift. Everything else - the TDLib session
 * key, the credentials cipher - is derived from it inside Kotlin, so no second secret exists to
 * keep in sync, and a lost Keychain item loses all derived keys together rather than leaving the
 * session database and the stored credentials disagreeing.
 */
class IosAppFacade(
    /** Base64 of the 32-byte Keychain root key; see [RootKeyMaterial] for why it is text. */
    rootKeyBase64: String,
    private val directories: IosStorageDirectories,
    clientVersion: String
) {

    // Randomness is not injected. It used to be a Swift-supplied `SecureRandomSource`, which
    // meant the shell had to construct a Kotlin ByteArray across the Objective-C bridge - a
    // signature nobody could verify without Xcode. arc4random_buf is the kernel generator on
    // Darwin, so keeping it in Kotlin removes the bridge and removes a silent way to ship weak
    // nonces. See Arc4RandomSource for why that matters to ChaCha20.
    private companion object {
        const val TAG: String = "IosAppFacade"
    }

    private val secureRandom: SecureRandomSource = Arc4RandomSource

    private val rootKey: RootKeyMaterial =
        RootKeyMaterial.resolve(rootKeyBase64) { size -> secureRandom.nextBytes(size) }

    /**
     * An uncaught exception inside a coroutine does not just log on Kotlin/Native: it reaches the
     * default handler, which terminates the process. Every failure the shell can recover from is
     * already reported through an `onResult`, so nothing should ever escape to that default.
     */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            SafeLog.e(TAG, "Uncaught coroutine failure", throwable)
        }
    )

    private val transport = CInteropTdJsonTransport().also { transport ->
        // Before createClientId: TDLib's default handler prints to stdout and aborts the process
        // on a fatal error, and on a device neither is observable.
        transport.installLogHandler(CInteropTdJsonTransport.LOG_LEVEL_INFO) { message ->
            SafeLog.w(TAG, "tdlib: " + message)
        }
    }


    private val databaseKeyProvider = RootKeyTdlibDatabaseKeyProvider(rootKey.bytes)

    /**
     * Kept because the shell's settings screen stores the Telegram API credentials through it. The
     * cipher is derived, not stored: same root key, same result, every launch.
     */
    val credentialCipher: RootKeyCredentialCipher =
        RootKeyCredentialCipher(rootKey.bytes) { size -> secureRandom.nextBytes(size) }

    /**
     * Non-null only when the stored key was missing or the wrong length and had to be minted
     * again. The shell writes it back to the Keychain; until it does, every launch would start
     * from a new session database, which is exactly the restore-mismatch upstream deletes the
     * old one for.
     */
    val rootKeyBase64ToPersist: String? = if (rootKey.wasRecreated) rootKey.base64 else null

    private val client: TdJsonTelegramClient = TdJsonTelegramClient(
        transport = transport,
        scope = scope,
        databaseKey = databaseKeyProvider.databaseKey(),
        // The client appends "tdlib-db" and "tdlib-files" itself, so it wants the app root.
        filesDirectory = directories.root.toString(),
        clientVersion = clientVersion,
        // The engine streams downloads itself; this hook exists for callers that resolve a path
        // they already own, and the shell has none.
        readFile = { null },
        wipeDatabaseDirectory = { directory -> DatabaseWiper.wipe(directory) },
    )

    // ---- observable state -----------------------------------------------------------------

    // StateFlow does not bridge usefully to Swift: it exports as an opaque object with no
    // subscription SwiftUI can drive a redraw from. The shell registers an observer instead and
    // is pushed values on the main thread, which is what SwiftUI requires for state mutation.

    private val _auth = MutableStateFlow<AuthSnapshot>(AuthSnapshot.of(AuthStatus.UNINITIALIZED))
    private val _connection = MutableStateFlow<ConnectionSnapshot>(ConnectionSnapshot.WAITING_FOR_NETWORK)
    private val _drives = MutableStateFlow<List<DriveSnapshot>>(emptyList())
    private val _downloads = MutableStateFlow<Map<String, DownloadSnapshot>>(emptyMap())

    /** Latest values, so a late observer does not start from a blank screen. */
    fun currentAuth(): AuthSnapshot = _auth.value
    fun currentConnection(): ConnectionSnapshot = _connection.value
    fun currentDrives(): List<DriveSnapshot> = _drives.value
    fun currentDownloads(): List<DownloadSnapshot> = _downloads.value.values.toList()

    private var observer: IosAppObserver? = null

    /**
     * Registers the shell's observer; passing `null` unregisters it. Every callback arrives on the
     * main thread. Current values are replayed at once so the observer never renders an empty
     * state that was already known.
     */
    fun setObserver(observer: IosAppObserver?) {
        this.observer = observer
        observer ?: return
        dispatch { it.onAuthChanged(_auth.value) }
        dispatch { it.onConnectionChanged(_connection.value) }
        dispatch { it.onDrivesChanged(_drives.value) }
        dispatch { it.onDownloadsChanged(_downloads.value.values.toList()) }
    }

    private fun dispatch(block: (IosAppObserver) -> Unit) {
        val target = observer ?: return
        scope.launch(Dispatchers.Main) { block(target) }
    }

    /**
     * Hands a result to the shell on the main queue.
     *
     * The shell's completions write SwiftUI state, and SwiftUI rejects that from any other thread.
     * Every coroutine here runs on [Dispatchers.IO], so without this hop a tap that completes
     * normally would still take the UI down.
     */
    private fun deliver(block: () -> Unit) {
        scope.launch(Dispatchers.Main) { block() }
    }

    private fun publishDrives(list: List<DriveSnapshot>) {
        _drives.value = list
        dispatch { it.onDrivesChanged(list) }
    }

    private fun publishDownloads() {
        val list = _downloads.value.values.toList()
        dispatch { it.onDownloadsChanged(list) }
    }

    init {
        // Crash diagnosis depends on this: TDLib's fatal handler aborts the process, so whatever
        // preceded the crash has to already be on disk. Swift created the logs directory before
        // this class was constructed, so the append target exists. Verbose stays on while the
        // sign-in flow is being diagnosed: the debug lines carry what TDLib actually answered.
        SafeLog.verbose = true
        SafeLog.sink = IosFileLogSink(directories.debugLogs + "/teledrive.log")

        scope.launch {
            client.authState.collect {
                _auth.value = it.toSnapshot()
                dispatch { observer -> observer.onAuthChanged(_auth.value) }
            }
        }
        scope.launch {
            client.connectionState.collect {
                _connection.value = it.toSnapshot()
                dispatch { observer -> observer.onConnectionChanged(_connection.value) }
            }
        }
    }

    // ---- lifecycle ------------------------------------------------------------------------

    /**
     * Starts the session.
     *
     * Only the receive loop used to be started here, so TDLib never received its parameters and
     * every relaunch fell back to the sign-in screen even though the session database was still
     * on disk. Stored credentials are replayed instead, which is what lets TDLib restore the
     * already-authorized account.
     */
    fun start() {
        client.engine.start()
        val stored = loadStoredCredentials()
        if (stored == null) {
            SafeLog.d(TAG, "start: no stored credentials yet")
            return
        }
        scope.launch {
            runCatching { client.start(stored) }
                .onFailure { SafeLog.e(TAG, "start: replaying credentials failed", it) }
        }
    }

    /** Stops TDLib cleanly; the engine drains its receive loop so the session database closes. */
    fun shutdown(onDone: () -> Unit) {
        scope.launch {
            runCatching { client.engine.close() }
            onDone()
        }
    }

    // ---- authentication -------------------------------------------------------------------

    fun submitCredentials(apiId: Int, apiHash: String, onResult: (String?) -> Unit) {
        scope.launch {
            val credentials = TelegramCredentials(apiId = apiId, apiHash = apiHash)
            val failure = runCatching {
                client.start(credentials)
                // Only stored once TDLib accepted them: a rejected pair must not be replayed on
                // the next launch, or the app would be stuck failing before the user can retype.
                storeCredentials(credentials)
            }.exceptionOrNull()
            val message = failure?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /** True when an API id/hash pair survives from an earlier launch. */
    fun hasStoredCredentials(): Boolean = loadStoredCredentials() != null

    /** Path of the encrypted credentials file; reported so the shell can show where state lives. */
    private fun credentialsFile(): String = directories.datastore + "/credentials.bin"

    private fun storeCredentials(credentials: TelegramCredentials) {
        runCatching {
            val plaintext = buildString {
                append(credentials.apiId)
                append('\n')
                append(credentials.apiHash)
            }.encodeToByteArray()
            val sealed = credentialCipher.encrypt(plaintext)
            writeBytes(credentialsFile(), sealed)
            SafeLog.d(TAG, "stored api credentials for the next launch")
        }.onFailure { SafeLog.e(TAG, "could not store api credentials", it) }
    }

    private fun loadStoredCredentials(): TelegramCredentials? = runCatching {
        val sealed = readBytes(credentialsFile()) ?: return null
        val plaintext = credentialCipher.decrypt(sealed).decodeToString()
        val parts = plaintext.split('\n')
        if (parts.size < 2) return null
        val id = parts[0].trim().toIntOrNull() ?: return null
        val hash = parts[1].trim()
        if (hash.isEmpty()) return null
        TelegramCredentials(apiId = id, apiHash = hash)
    }.getOrElse {
        // A key rotation makes old ciphertext undecryptable. Dropping it sends the user to the
        // sign-in screen once instead of failing on every launch.
        SafeLog.w(TAG, "stored api credentials unreadable; asking again")
        null
    }

    fun submitPhoneNumber(phoneNumber: String, onResult: (String?) -> Unit) =
        unitCall(onResult) {
            // setAuthenticationPhoneNumber is only valid in authorizationStateWaitPhoneNumber.
            // The shell submits credentials and the number back to back, and the round trip that
            // walks TDLib from waitTdlibParameters to waitPhoneNumber has to finish first or TDLib
            // rejects the number with a 400.
            val reached = withTimeoutOrNull(30.seconds) {
                client.authState.first { it is TelegramAuthState.WaitingForPhoneNumber }
            }
            if (reached == null) {
                val sink = SafeLog.sink
                val tail = (sink as? IosFileLogSink)?.readTail().orEmpty()
                error(
                    "Telegram did not reach the phone number step.\n--- log tail ---\n" +
                        tail.ifBlank { "(no log output)" },
                )
            }
            client.submitPhoneNumber(phoneNumber)
        }

    fun submitCode(code: String, onResult: (String?) -> Unit) =
        unitCall(onResult) { client.submitCode(code) }

    fun submitEmailAddress(email: String, onResult: (String?) -> Unit) =
        unitCall(onResult) { client.submitEmailAddress(email) }

    fun submitEmailCode(code: String, onResult: (String?) -> Unit) =
        unitCall(onResult) { client.submitEmailCode(code) }

    fun submitPassword(password: String, onResult: (String?) -> Unit) =
        unitCall(onResult) { client.submitPassword(password) }

    fun requestQrCodeAuthentication(onResult: (String?) -> Unit) =
        unitCall(onResult) { client.requestQrCodeAuthentication() }

    fun resendCode(onResult: (String?) -> Unit) =
        unitCall(onResult) { client.resendCode() }

    fun restartAuthentication(onResult: (String?) -> Unit) =
        unitCall(onResult) { client.restartAuthentication() }

    fun logout(onResult: (String?) -> Unit) =
        unitCall(onResult) { client.logout() }

    fun currentUser(onResult: (UserSnapshot?, String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.getCurrentUser() }
            val user = result.getOrNull()?.toSnapshot()
            val message = result.exceptionOrNull()?.message
            deliver { onResult(user, message) }
        }
    }

    // ---- drives ---------------------------------------------------------------------------

    /**
     * Refreshes drives from a persisted chat-id list. TDLib keeps no notion of "my storage
     * chats", so the shell owns that list and hands it back here.
     */
    fun refreshDrives(chatIds: List<Long>, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.listStorageChannels(chatIds) }
            result.getOrNull()?.let { list -> publishDrives(list.map { it.toSnapshot() }) }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(message) }
        }
    }

    fun refreshDrives(onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.listStorageChannels() }
            result.getOrNull()?.let { list -> publishDrives(list.map { it.toSnapshot() }) }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(message) }
        }
    }

    fun createDrive(label: String, onResult: (DriveSnapshot?, String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.createStorageChannel(label) }
            val channel = result.getOrNull()
            if (channel != null) publishDrives(_drives.value + channel.toSnapshot())
            val snapshot = channel?.toSnapshot()
            val message = result.exceptionOrNull()?.message
            deliver { onResult(snapshot, message) }
        }
    }

    fun renameDrive(chatId: Long, label: String, onResult: (String?) -> Unit) =
        unitCall(onResult) { client.renameStorageChannel(chatId, label) }

    fun deleteDrive(chatId: Long, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.deleteStorageChannel(chatId) }
            if (result.isSuccess) {
                publishDrives(_drives.value.filterNot { it.chatId == chatId })
            }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(message) }
        }
    }

    // ---- files ----------------------------------------------------------------------------

    /**
     * @param onResult receives the page, the cursor for the next page (0 when done) and an error.
     */
    fun listFiles(
        chatId: Long,
        fromMessageId: Long,
        limit: Int,
        onResult: (FilePageSnapshot?, String?) -> Unit
    ) {
        scope.launch {
            val result = runCatching { client.fetchDocuments(chatId, fromMessageId, limit) }
            val page = result.getOrNull()?.let {
                FilePageSnapshot(it.documents.map { document -> document.toSnapshot() }, it.nextFromMessageId)
            }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(page, message) }
        }
    }

    /**
     * Streams a download, reporting progress into [downloads] so the shell can observe it without
     * the caller having to keep a callback alive while the list scrolls.
     */
    fun downloadFile(remoteFileId: String, onResult: (String?, String?) -> Unit) {
        if (activeDownloads.containsKey(remoteFileId)) {
            deliver { onResult(null, "already downloading") }
            return
        }
        val job = scope.launch {
            runCatching {
                client.downloadDocument(remoteFileId).collect { event ->
                    when (event) {
                        is TelegramDownloadEvent.Progress -> updateDownload(remoteFileId) {
                            it.copy(
                                transferredBytes = event.transferredBytes,
                                totalBytes = event.totalBytes,
                                state = DownloadState.DOWNLOADING
                            )
                        }
                        is TelegramDownloadEvent.Completed -> updateDownload(remoteFileId) {
                            it.copy(
                                transferredBytes = event.sizeBytes,
                                totalBytes = event.sizeBytes,
                                state = DownloadState.COMPLETED,
                                localPath = event.localPath
                            )
                        }
                    }
                }
            }.onSuccess {
                val path = _downloads.value[remoteFileId]?.localPath
                deliver { onResult(path, null) }
            }.onFailure { error ->
                updateDownload(remoteFileId) { it.copy(state = DownloadState.FAILED) }
                val message = error.message
                deliver { onResult(null, message) }
            }
            activeDownloads.remove(remoteFileId)
        }
        activeDownloads[remoteFileId] = job
    }

    /**
     * Uploads one local file into a drive chat. Progress is not bridged: the shell refreshes the
     * list once this completes, which matches how the upstream app behaves after a send.
     *
     * [mimeType] decides how Telegram stores the file. Sending everything as a document is what
     * made pictures and videos appear not to have uploaded at all: they landed as attachments, so
     * no preview and no streaming, and the drive's photo/video search never saw them. An empty
     * type keeps the old behaviour rather than guessing.
     *
     * [width], [height] and [durationSeconds] are measured by the shell, because only it can decode
     * the asset. Zero means unknown, which Telegram accepts and fills in server-side.
     */
    fun uploadFile(
        localPath: String,
        fileName: String,
        mimeType: String,
        width: Int,
        height: Int,
        durationSeconds: Int,
        chatId: Long,
        onResult: (String?) -> Unit,
    ) = unitCall(onResult) {
        client.uploadMedia(
            chatId = chatId,
            localPath = localPath,
            fileName = fileName,
            mimeType = mimeType,
            caption = "",
            kind = TelegramMediaKind.fromMimeType(mimeType),
            width = width,
            height = height,
            durationSeconds = durationSeconds,
        ).collect { }
    }

    /** Kept for callers that have no MIME type at hand; never a photo or a video. */
    fun uploadFile(localPath: String, fileName: String, chatId: Long, onResult: (String?) -> Unit) =
        uploadFile(localPath, fileName, "", 0, 0, 0, chatId, onResult)

    fun cancelDownload(remoteFileId: String) {
        activeDownloads.remove(remoteFileId)?.cancel()
        updateDownload(remoteFileId) { it.copy(state = DownloadState.CANCELLED) }
    }

    private val activeDownloads = mutableMapOf<String, Job>()

    private fun updateDownload(remoteFileId: String, transform: (DownloadSnapshot) -> DownloadSnapshot) {
        val current = _downloads.value[remoteFileId]
            ?: DownloadSnapshot(remoteFileId, 0, 0, DownloadState.QUEUED, "")
        _downloads.value = _downloads.value + (remoteFileId to transform(current))
        publishDownloads()
    }

    // ---- helpers --------------------------------------------------------------------------

    // Single overload on purpose: a second one taking `suspend () -> String` erases to the same
    // JVM signature and makes every call site ambiguous. Callers whose block returns a value just
    // let it drop; the result of these calls is the error, not a return value.
    private fun unitCall(onResult: (String?) -> Unit, block: suspend () -> Unit) {
        scope.launch {
            val failure = runCatching { block() }.exceptionOrNull()
            val message = failure?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Snapshots
//
// Flattened on purpose. A Kotlin sealed class exports to Objective-C as a class hierarchy the
// Swift side must downcast through, and `object` members export as singletons reached by a
// generated `shared` property; both are easy to get subtly wrong and impossible to check without
// an Apple toolchain. One data class plus one enum carries the same information, is exhaustively
// switchable in Swift, and cannot fail to bridge.
// ---------------------------------------------------------------------------------------------

enum class AuthStatus {
    UNINITIALIZED,
    INITIALIZING,
    WAITING_FOR_PHONE_NUMBER,
    WAITING_FOR_CODE,
    WAITING_FOR_QR_SCAN,
    WAITING_FOR_EMAIL_ADDRESS,
    WAITING_FOR_EMAIL_CODE,
    WAITING_FOR_PASSWORD,
    REGISTRATION_REQUIRED,
    FAILED,
    READY,
    LOGGING_OUT,
    CLOSED
}

/**
 * The authentication state as the shell sees it.
 *
 * Only the field that belongs to [status] carries meaning; the rest are empty. Keeping them all
 * present means the shell can switch once on [status] and read the field it needs, instead of
 * downcasting to a subtype first.
 */
data class AuthSnapshot(
    val status: AuthStatus,
    val phoneNumber: String,
    /** Lower-case delivery channel such as "sms" or "telegram_app"; display only. */
    val channel: String,
    val codeLength: Int,
    val resendTimeoutSeconds: Int,
    /** QR login URI, present only while [AuthStatus.WAITING_FOR_QR_SCAN]. */
    val link: String,
    /** Masked destination shown while waiting for an email code. */
    val emailPattern: String,
    /** Password hint from Telegram, or empty. */
    val passwordHint: String,
    /** Failure text, present only while [AuthStatus.FAILED]. */
    val message: String
) {
    //
    // Plain Boolean flags so the Swift shell never has to switch on a Kotlin enum:
    // Kotlin enums export to Swift as classes, which Swift cannot exhaustively switch on
    // and which therefore need an unreachable default branch at every call site.
    //
    val isReady: Boolean get() = status == AuthStatus.READY
    val isWaitingForPhoneNumber: Boolean get() = status == AuthStatus.WAITING_FOR_PHONE_NUMBER
    val isWaitingForCode: Boolean get() = status == AuthStatus.WAITING_FOR_CODE
    val isWaitingForQrScan: Boolean get() = status == AuthStatus.WAITING_FOR_QR_SCAN
    val isWaitingForEmailAddress: Boolean get() = status == AuthStatus.WAITING_FOR_EMAIL_ADDRESS
    val isWaitingForEmailCode: Boolean get() = status == AuthStatus.WAITING_FOR_EMAIL_CODE
    val isWaitingForPassword: Boolean get() = status == AuthStatus.WAITING_FOR_PASSWORD
    val isRegistrationRequired: Boolean get() = status == AuthStatus.REGISTRATION_REQUIRED
    val isFailed: Boolean get() = status == AuthStatus.FAILED

    /**
     * True while the shell still has to collect api_id, api_hash and the phone number. Before
     * TDLib has been handed credentials its state is UNINITIALIZED and after they are accepted it
     * is WAITING_FOR_PHONE_NUMBER, and both mean "show the sign-in form" to the shell.
     */
    val needsCredentials: Boolean
        get() = status == AuthStatus.UNINITIALIZED || status == AuthStatus.WAITING_FOR_PHONE_NUMBER
    val isTerminating: Boolean get() = status == AuthStatus.LOGGING_OUT || status == AuthStatus.CLOSED

    companion object {
        fun of(status: AuthStatus): AuthSnapshot = AuthSnapshot(
            status = status,
            phoneNumber = "",
            channel = "",
            codeLength = 0,
            resendTimeoutSeconds = 0,
            link = "",
            emailPattern = "",
            passwordHint = "",
            message = ""
        )
    }
}

enum class ConnectionSnapshot { WAITING_FOR_NETWORK, CONNECTING, UPDATING, READY }

enum class DownloadState { QUEUED, DOWNLOADING, COMPLETED, FAILED, CANCELLED }

data class UserSnapshot(
    val id: Long,
    val firstName: String,
    val lastName: String,
    val username: String,
    val phoneNumber: String,
    val isPremium: Boolean
)

data class DriveSnapshot(
    val chatId: Long,
    val title: String,
    val documentCount: Int,
    val photoPath: String
)

data class FileSnapshot(
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val caption: String,
    val dateSeconds: Int
)

data class FilePageSnapshot(
    val files: List<FileSnapshot>,
    /** 0 means the drive has been read to the end. */
    val nextFromMessageId: Long
)

data class DownloadSnapshot(
    val remoteFileId: String,
    val transferredBytes: Long,
    val totalBytes: Long,
    val state: DownloadState,
    val localPath: String
) {
    //
    // Mirrors [state] for the same reason as the AuthSnapshot flags above: the Swift shell
    // reads Booleans instead of comparing class instances produced from a Kotlin enum.
    //
    val isDownloading: Boolean get() = state == DownloadState.DOWNLOADING
    val isCompleted: Boolean get() = state == DownloadState.COMPLETED
    val isFailed: Boolean get() = state == DownloadState.FAILED

    /** 0.0 until TDLib reports a total size; otherwise the completed fraction in 0.0..1.0. */
    val fraction: Double
        get() = if (totalBytes <= 0L) {
            0.0
        } else {
            (transferredBytes.toDouble() / totalBytes.toDouble()).coerceAtMost(1.0)
        }
}

private fun TelegramAuthState.toSnapshot(): AuthSnapshot = when (this) {
    TelegramAuthState.Uninitialized -> AuthSnapshot.of(AuthStatus.UNINITIALIZED)
    TelegramAuthState.Initializing -> AuthSnapshot.of(AuthStatus.INITIALIZING)
    TelegramAuthState.WaitingForPhoneNumber -> AuthSnapshot.of(AuthStatus.WAITING_FOR_PHONE_NUMBER)
    is TelegramAuthState.WaitingForCode -> AuthSnapshot.of(AuthStatus.WAITING_FOR_CODE).copy(
        phoneNumber = phoneNumber,
        channel = channel.name.lowercase(),
        codeLength = codeLength ?: 0,
        resendTimeoutSeconds = resendTimeoutSeconds
    )
    is TelegramAuthState.WaitingForQrScan -> AuthSnapshot.of(AuthStatus.WAITING_FOR_QR_SCAN)
        .copy(link = link)
    TelegramAuthState.WaitingForEmailAddress -> AuthSnapshot.of(AuthStatus.WAITING_FOR_EMAIL_ADDRESS)
    is TelegramAuthState.WaitingForEmailCode -> AuthSnapshot.of(AuthStatus.WAITING_FOR_EMAIL_CODE)
        .copy(emailPattern = emailPattern, codeLength = codeLength ?: 0)
    is TelegramAuthState.WaitingForPassword -> AuthSnapshot.of(AuthStatus.WAITING_FOR_PASSWORD)
        .copy(passwordHint = passwordHint.orEmpty())
    TelegramAuthState.RegistrationRequired -> AuthSnapshot.of(AuthStatus.REGISTRATION_REQUIRED)
    is TelegramAuthState.Failed -> AuthSnapshot.of(AuthStatus.FAILED).copy(message = message)
    TelegramAuthState.Ready -> AuthSnapshot.of(AuthStatus.READY)
    TelegramAuthState.LoggingOut -> AuthSnapshot.of(AuthStatus.LOGGING_OUT)
    TelegramAuthState.Closed -> AuthSnapshot.of(AuthStatus.CLOSED)
}

private fun TelegramConnectionState.toSnapshot(): ConnectionSnapshot = when (this) {
    TelegramConnectionState.WAITING_FOR_NETWORK -> ConnectionSnapshot.WAITING_FOR_NETWORK
    TelegramConnectionState.CONNECTING -> ConnectionSnapshot.CONNECTING
    TelegramConnectionState.UPDATING -> ConnectionSnapshot.UPDATING
    TelegramConnectionState.READY -> ConnectionSnapshot.READY
}

private fun TelegramUser.toSnapshot() = UserSnapshot(
    id = id,
    firstName = firstName,
    lastName = lastName,
    username = username.orEmpty(),
    phoneNumber = phoneNumber,
    isPremium = isPremium
)

private fun StorageChannel.toSnapshot() = DriveSnapshot(
    chatId = chatId,
    title = title,
    documentCount = documentCount,
    photoPath = photoPath.orEmpty()
)

private fun RemoteDocument.toSnapshot() = FileSnapshot(
    chatId = chatId,
    messageId = messageId,
    remoteFileId = remoteFileId,
    fileName = fileName,
    mimeType = mimeType,
    sizeBytes = sizeBytes,
    caption = caption,
    dateSeconds = dateSeconds
)


//
// Top-level factories. A Kotlin `companion object` member reaches Swift through the
// generated companion wrapper, whose exact spelling differs between Kotlin releases;
// a top-level function is exported as a stable `IosAppFacadeKt.` free function instead.
//
fun initialAuthSnapshot(): AuthSnapshot = AuthSnapshot.of(AuthStatus.UNINITIALIZED)

fun initialConnectionSnapshot(): ConnectionSnapshot = ConnectionSnapshot.WAITING_FOR_NETWORK
