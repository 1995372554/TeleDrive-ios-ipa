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
import com.drdisagree.teledrive.core.telegram.TelegramUploadEvent
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.core.telegram.tdjson.CInteropTdJsonTransport
import com.drdisagree.teledrive.core.telegram.tdjson.TdJsonTelegramClient
import com.drdisagree.teledrive.core.telegram.tdjson.base64Encode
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

        /**
         * How long a drive's file count is trusted before it is measured again.
         *
         * Counting one channel is up to five requests, and the count only changes when the user
         * uploads or deletes something. Ten minutes is short enough that a drive opened during a
         * session shows a believable number and long enough that relaunching the app - which is
         * what the shell does after every import - costs nothing.
         */
        const val COUNT_MAX_AGE_SECONDS: Long = 600L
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
        // The engine streams downloads itself, but it asks this hook for the bytes of a file whose
        // path TDLib reports. Answering null here made every preview empty: fetchThumbnail resolved
        // the right file id, downloaded it, then read nothing back and returned null.
        readFile = { path -> readBytes(path) },
        wipeDatabaseDirectory = { directory -> DatabaseWiper.wipe(directory) },
    )

    // ---- observable state -----------------------------------------------------------------

    /**
     * Everything the shell can show without waiting for Telegram.
     *
     * Read synchronously on the main thread by the shell at launch: opening the list from disk is
     * what removes the blank pause, and the network answer only has to correct it afterwards.
     */
    private val cache = IosDriveCache(directories)

    // StateFlow does not bridge usefully to Swift: it exports as an opaque object with no
    // subscription SwiftUI can drive a redraw from. The shell registers an observer instead and
    // is pushed values on the main thread, which is what SwiftUI requires for state mutation.

    private val _auth = MutableStateFlow<AuthSnapshot>(AuthSnapshot.of(AuthStatus.UNINITIALIZED))
    private val _connection = MutableStateFlow<ConnectionSnapshot>(ConnectionSnapshot.WAITING_FOR_NETWORK)
    private val _drives = MutableStateFlow<List<DriveSnapshot>>(emptyList())
    private val _downloads = MutableStateFlow<Map<String, DownloadSnapshot>>(emptyMap())
    private val _uploads = MutableStateFlow<Map<String, UploadSnapshot>>(emptyMap())

    /**
     * Each drive's current file list, keyed by chat id.
     *
     * Held here rather than only in the shell so an upload can insert its new file into a list the
     * shell is already showing. The alternative was a full refetch after every send, which is a
     * server-side search per upload and still leaves the row missing for however long it takes.
     */
    private val _files = MutableStateFlow<Map<Long, List<FileSnapshot>>>(emptyMap())

    /** Latest values, so a late observer does not start from a blank screen. */
    fun currentAuth(): AuthSnapshot = _auth.value
    fun currentConnection(): ConnectionSnapshot = _connection.value
    fun currentDrives(): List<DriveSnapshot> = _drives.value
    fun currentDownloads(): List<DownloadSnapshot> = _downloads.value.values.toList()
    fun currentUploads(): List<UploadSnapshot> = _uploads.value.values.toList()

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
        dispatch { it.onUploadsChanged(_uploads.value.values.toList()) }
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

    /**
     * The list to publish after a scan scoped to [scope].
     *
     * With an empty scope the scan covered the whole account, so its answer is the list. Otherwise
     * only the drives it mentions are replaced - in place, keeping their position - and everything
     * else already on screen survives. Without this, recounting one drive after an upload replaced
     * the whole drive list with that single row.
     *
     * A drive in the scope that the scan did not return is left alone rather than dropped: the
     * search that produced the answer can miss a channel Telegram has not indexed yet, and losing a
     * drive row because its own recount came back empty would be worse than a stale badge.
     */
    private fun mergeScoped(fresh: List<DriveSnapshot>, scope: List<Long>): List<DriveSnapshot> {
        if (scope.isEmpty()) return fresh
        val byId = fresh.associateBy { it.chatId }
        val merged = _drives.value.map { existing -> byId[existing.chatId] ?: existing }
        val known = merged.mapTo(HashSet()) { it.chatId }
        // A drive the list did not have yet (created on another device, discovered by this scan)
        // is appended rather than ignored.
        return merged + fresh.filterNot { it.chatId in known }
    }

    private fun publishDownloads() {
        val list = _downloads.value.values.toList()
        dispatch { it.onDownloadsChanged(list) }
    }

    private fun publishUploads() {
        val list = _uploads.value.values.toList()
        dispatch { it.onUploadsChanged(list) }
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
     * The drives cached by an earlier launch, with no network involved.
     *
     * Called by the shell on the very first frame. Before this existed the list screen was empty
     * until a full account scan finished - search plus every chat-list page plus, per drive, up to
     * five count requests - which on a real account is several seconds of nothing.
     */
    fun cachedDrives(): List<DriveSnapshot> = runCatching {
        cache.loadDrives().map { it.toSnapshot() }
    }.getOrElse {
        SafeLog.w(TAG, "could not read cached drives", it)
        emptyList()
    }

    /**
     * Refreshes drives from a persisted chat-id list. TDLib keeps no notion of "my storage
     * chats", so the shell owns that list and hands it back here.
     */
    fun refreshDrives(chatIds: List<Long>, onResult: (String?) -> Unit) {
        scope.launch {
            // `client` is the concrete client, and an override cannot carry a default value, so
            // the parameter is spelled out. `null` means "recount everything", which is what this
            // uncached entry point is for.
            val result = runCatching { client.listStorageChannels(chatIds, recountChatIds = null) }
            result.getOrNull()?.let { list -> publishDrives(list.map { it.toSnapshot() }) }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(message) }
        }
    }

    fun refreshDrives(onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.listStorageChannels(emptyList(), recountChatIds = null) }
            result.getOrNull()?.let { list -> publishDrives(list.map { it.toSnapshot() }) }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(message) }
        }
    }

    /**
     * Refreshes the drive list using the cached counts as the starting point.
     *
     * The difference from [refreshDrives] is what happens to the counts. Listing a channel is one
     * search; measuring how many files it holds is up to five more requests per channel, and doing
     * all of them on every launch is the whole reason the list used to stay blank. Here the cached
     * counts are published first, and the scan only recount sits entries older than
     * [COUNT_MAX_AGE_SECONDS]. Drives whose counts are still fresh keep their badge and cost
     * nothing.
     *
     * The result is published in two steps: cache first (so the list appears immediately), then the
     * corrected list once the scan finishes. A failure to scan leaves the cached list on screen
     * rather than replacing it with an error.
     *
     * [chatIds] is a **scope**, not the whole set: an upload or a delete passes exactly one id to
     * refresh that drive's badge. Publishing only the listed drives would then shrink the list on
     * screen to that one row, so a partial scope is merged into what is already published and the
     * existing order is kept. An empty scope means "the whole account" and replaces as before.
     */
    fun refreshDrivesCached(chatIds: List<Long>, forceRecount: Boolean, onResult: (String?) -> Unit) {
        val cached = cachedDrives()
        if (cached.isNotEmpty()) publishDrives(cached)

        scope.launch {
            val now = currentTimeSeconds()
            val cachedById = cache.loadDrives().associateBy { it.chatId }
            // Ids worth a real recount: unknown to the cache, or old enough that the number may
            // have moved. Everything else is trusted as-is.
            val needRecount = chatIds.filter { id ->
                val stored = cachedById[id]
                forceRecount || stored == null ||
                    cache.isCountStale(stored, now, COUNT_MAX_AGE_SECONDS)
            }.toSet()

            val result = runCatching {
                client.listStorageChannels(chatIds, recountChatIds = needRecount)
            }
            val failure = result.exceptionOrNull()
            if (failure != null) {
                // Keep showing the cache; the badge may be stale but the drive is still there.
                SafeLog.w(TAG, "drive refresh failed; keeping the cached list", failure)
                deliver { onResult(failure.message ?: failure::class.simpleName) }
                return@launch
            }
            val listed = result.getOrThrow()
            // A drive the client skipped counting arrives with -1. That is not a drive with no
            // files: it means "keep the number you already had", so substitute the cached count
            // rather than letting the badge drop to zero and back up on the next launch.
            val snapshots = listed.map { channel ->
                val count = if (channel.documentCount >= 0) {
                    channel.documentCount
                } else {
                    cachedById[channel.chatId]?.documentCount ?: 0
                }
                channel.toSnapshot().copy(documentCount = count)
            }
            publishDrives(mergeScoped(snapshots, chatIds))
            runCatching {
                cache.mergeDrives(
                    drives = snapshots.map { it.toCached(now) },
                    counted = needRecount,
                )
            }.onFailure { SafeLog.w(TAG, "could not write the drive cache", it) }
            deliver { onResult(null) }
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
                // Both caches are dropped together. The drive row alone would leave its file page
                // on disk, and a later drive that happened to reuse this chat id would open onto
                // the dead one's listing.
                cache.dropDrive(chatId)
                _files.value = _files.value - chatId
            }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(message) }
        }
    }

    // ---- files ----------------------------------------------------------------------------

    /**
     * Opens a drive: the cached first page first, then whatever Telegram says has changed.
     *
     * The order is the whole point. Reading the cache first is what removes the pause where the
     * list was blank while a search ran; the server answer then only has to add what is new. When
     * the first page's newest message id matches the cached one, nothing changed, so the cached
     * page is confirmed as current and the file is left alone - which is what makes the second and
     * later launches cost no server work at all.
     *
     * With [fromMessageId] at 0 this is the first page, so the cache applies. A deeper page is a
     * scroll, and is passed straight through: paging is not cached, because a scroll through a
     * large drive would write the same file hundreds of times to save one search.
     */
    fun listFiles(
        chatId: Long,
        fromMessageId: Long,
        limit: Int,
        onResult: (FilePageSnapshot?, String?) -> Unit
    ) {
        val isFirstPage = fromMessageId == 0L
        if (isFirstPage) {
            val cached = cache.loadPage(chatId)
            val fallback = _files.value[chatId].orEmpty()
            val initial = cached?.let { page -> page.files.map { it.toSnapshot(chatId) } }
                ?: fallback.takeIf { it.isNotEmpty() }
            if (initial != null) {
                publishFiles(chatId, initial)
                // Cursor 0, always. Reporting the cached oldest id here would make the list ask
                // for page 2 the moment it appears, so opening a drive would cost two searches
                // for one screenful - and on a busy account that is a FLOOD_WAIT away from an
                // empty list. The network answer below supplies the real cursor within a second.
                onResult(FilePageSnapshot(initial, 0L), null)
            }
        }
        scope.launch {
            val result = runCatching { client.fetchDocuments(chatId, fromMessageId, limit) }
            // The raw documents are kept next to the snapshot: the cache stores the same rows in
            // its own shape, and a snapshot has already dropped the fields that mapping needs.
            val fetched = result.getOrNull()
            val page = fetched?.let {
                FilePageSnapshot(it.documents.map { document -> document.toSnapshot() }, it.nextFromMessageId)
            }
            if (page != null && fetched != null) {
                if (isFirstPage) {
                    val cached = cache.loadPage(chatId)
                    val newest = page.files.maxOfOrNull { it.messageId } ?: 0L
                    if (cached != null && cached.newestMessageId == newest && newest > 0L) {
                        // Same head as the cache: nothing is new, so keep the cached page (which
                        // may hold more rows than this response) and just refresh its age.
                        cache.touchPage(chatId, cached)
                        val keptFiles = cached.files.map { it.toSnapshot(chatId) }
                        publishFiles(chatId, keptFiles)
                        // Cursor 0 for the same reason as the cache-hit path: the rows are already
                        // on screen, so there is nothing for the list to page into. Scrolling past
                        // the end asks again and gets the real cursor from the else branch.
                        val kept = FilePageSnapshot(keptFiles, 0L)
                        deliver { onResult(kept, null) }
                        return@launch
                    }
                    cache.storePage(
                        chatId,
                        IosDriveCache.CachedPage(
                            chatId = chatId,
                            newestMessageId = newest,
                            oldestMessageId = page.files.minOfOrNull { it.messageId } ?: 0L,
                            complete = page.nextFromMessageId == 0L,
                            cachedAtSeconds = currentTimeSeconds(),
                            files = fetched.documents.map { it.toCached() },
                        ),
                    )
                    // Merged, not replaced. The cache-hit path above returns a cursor, so the
                    // list asks for page 2 immediately; if that answer arrives first, a plain
                    // assignment here would throw those older rows away and the list would visibly
                    // shrink. Rows below the first page's oldest id are kept, anything newer or
                    // overlapping comes from the server answer.
                    val pageOldest = page.files.minOfOrNull { it.messageId } ?: 0L
                    val older = _files.value[chatId].orEmpty()
                        .filter { it.messageId < pageOldest && page.files.none { f -> f.messageId == it.messageId } }
                    publishFiles(chatId, page.files + older)
                } else {
                    val merged = _files.value[chatId].orEmpty() + page.files
                        .filterNot { fresh -> _files.value[chatId].orEmpty().any { it.messageId == fresh.messageId } }
                    publishFiles(chatId, merged)
                }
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
     * Uploads one local file into a drive chat, reporting progress as it goes.
     *
     * [mimeType] decides how Telegram stores the file. Sending everything as a document is what
     * made pictures and videos appear not to have uploaded at all: they landed as attachments, so
     * no preview and no streaming, and the drive's photo/video search never saw them. An empty
     * type keeps the old behaviour rather than guessing.
     *
     * [width], [height] and [durationSeconds] are measured by the shell, because only it can decode
     * the asset. Zero means unknown, which Telegram accepts and fills in server-side.
     *
     * [localId] is the shell's own identifier for this row, so a progress update can be matched to
     * the list item that started it even while the list is scrolling. Progress is pushed through
     * [UploadSnapshot] rather than a callback so a transfer survives the sheet being dismissed.
     *
     * On success the new file is inserted at the top of the visible list and the cache, which is
     * what makes it appear without a relaunch: the alternative was asking the user to reopen the
     * app, and that was the complaint this replaces.
     */
    fun uploadFile(
        localId: String,
        localPath: String,
        fileName: String,
        mimeType: String,
        width: Int,
        height: Int,
        durationSeconds: Int,
        chatId: Long,
        onResult: (String?) -> Unit,
    ) {
        val totalBytes = runCatching { fileSizeOf(localPath) }.getOrDefault(0L)
        updateUpload(localId) {
            UploadSnapshot(
                localId = localId,
                chatId = chatId,
                fileName = fileName,
                localPath = localPath,
                transferredBytes = 0,
                totalBytes = totalBytes,
                state = UploadState.QUEUED,
                message = "",
                messageId = 0,
                remoteFileId = "",
                width = width,
                height = height,
                durationSeconds = durationSeconds,
            )
        }
        scope.launch {
            val failure = runCatching {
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
                ).collect { event ->
                    when (event) {
                        is TelegramUploadEvent.Started -> updateUpload(localId) {
                            it.copy(state = UploadState.UPLOADING)
                        }
                        is TelegramUploadEvent.Progress -> updateUpload(localId) {
                            it.copy(
                                state = UploadState.UPLOADING,
                                transferredBytes = event.transferredBytes,
                                totalBytes = if (event.totalBytes > 0) event.totalBytes else it.totalBytes,
                            )
                        }
                        is TelegramUploadEvent.Completed -> {
                            val document = event.document
                            insertUploaded(chatId, document)
                            // The row is retired here rather than kept as a "completed" entry: the
                            // file is now a real row in the list, so a second row for the same
                            // upload would be a duplicate on screen and would accumulate for as
                            // long as the app runs. The shell knows the transfer it started, so it
                            // does not need this record to decide whether to scroll.
                            _uploads.value = _uploads.value - localId
                            publishUploads()
                        }
                    }
                }
            }.exceptionOrNull()
            if (failure != null) {
                updateUpload(localId) {
                    it.copy(
                        state = UploadState.FAILED,
                        message = failure.message ?: failure::class.simpleName.orEmpty(),
                    )
                }
            }
            val message = failure?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /** Kept for callers that have no MIME type at hand; never a photo or a video. */
    fun uploadFile(localPath: String, fileName: String, chatId: Long, onResult: (String?) -> Unit) =
        uploadFile(
            localId = "legacy-" + localPath + "-" + currentTimeSeconds(),
            localPath = localPath,
            fileName = fileName,
            mimeType = "",
            width = 0,
            height = 0,
            durationSeconds = 0,
            chatId = chatId,
            onResult = onResult,
        )

    /**
     * Clears a finished or failed upload row.
     *
     * Called by the shell after the user has acknowledged a failure or once a successful row has
     * been folded into the list. The transfer itself is never interrupted here: cancelling TDLib's
     * send half-way leaves a partially uploaded file behind on the server, so this only drops the
     * bookkeeping.
     */
    fun dismissUpload(localId: String) {
        if (_uploads.value.containsKey(localId)) {
            _uploads.value = _uploads.value - localId
            publishUploads()
        }
    }

    /**
     * Telegram's own thumbnail for one file, base64-encoded.
     *
     * Backed by TDLib's generated preview, so it works for a file that was uploaded from another
     * platform and has never been downloaded here. Returns a JPEG/WebP payload, which the shell
     * turns into a `UIImage`; there is no path to hand back because the preview lands in TDLib's
     * own cache directory and Swift never resolves those.
     *
     * Base64 text rather than a `ByteArray` for the same reason as [RootKeyMaterial]: a
     * `KotlinByteArray` has no stable Swift spelling, while a `String` crosses the bridge as an
     * `NSString` and decodes with `Data(base64Encoded:)`.
     */
    fun loadThumbnail(chatId: Long, messageId: Long, onResult: (String?, String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.fetchThumbnail(chatId, messageId) }
            val encoded = result.getOrNull()?.takeIf { it.isNotEmpty() }?.base64Encode()
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(encoded, message) }
        }
    }

    /**
     * Deletes files from a drive.
     *
     * `revoke` is true inside the client, so the message disappears for every member rather than
     * only for this device, and the cached page is dropped so the row does not come back on the
     * next launch. The shell asks for confirmation before calling this; the engine does not, since
     * a second dialog here would be one the user already answered.
     */
    fun deleteFiles(chatId: Long, messageIds: List<Long>, onResult: (String?) -> Unit) {
        if (messageIds.isEmpty()) {
            deliver { onResult(null) }
            return
        }
        scope.launch {
            val result = runCatching { client.deleteMessages(chatId, messageIds) }
            if (result.isSuccess) {
                val removed = messageIds.toSet()
                val remaining = _files.value[chatId]
                    ?.filterNot { it.messageId in removed }
                    ?: emptyList()
                publishFiles(chatId, remaining)
                runCatching { cache.forgetFiles(chatId, removed) }
                    .onFailure { SafeLog.w(TAG, "could not drop deleted files from the cache", it) }
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /** Re-sends a file whose upload failed, reusing the bytes the shell already staged. */
    fun retryUpload(localId: String, onResult: (String?) -> Unit) {
        val pending = _uploads.value[localId] ?: return deliver { onResult("no such upload") }
        updateUpload(localId) { it.copy(state = UploadState.QUEUED, message = "") }
        uploadFile(
            localId = localId,
            localPath = pending.localPath,
            fileName = pending.fileName,
            mimeType = mimeTypeOf(pending.fileName),
            // Carried over from the first attempt: a retried photo with zero dimensions is stored
            // without a preview, which is the bug this row exists to recover from.
            width = pending.width,
            height = pending.height,
            durationSeconds = pending.durationSeconds,
            chatId = pending.chatId,
            onResult = onResult,
        )
    }

    private fun insertUploaded(chatId: Long, document: RemoteDocument) {
        val snapshot = document.toSnapshot()
        val existing = _files.value[chatId].orEmpty()
        // Newest first, and a duplicate message id (a re-send that reused the same file) replaces
        // its old row instead of appearing twice.
        val merged = (listOf(snapshot) + existing.filterNot { it.messageId == snapshot.messageId })
        publishFiles(chatId, merged)
        runCatching {
            val page = cache.loadPage(chatId)
            val files = buildList {
                document.toCached().let { add(it) }
                page?.files?.filterNot { it.messageId == document.messageId }?.let { addAll(it) }
            }
            cache.storePage(
                chatId,
                IosDriveCache.CachedPage(
                    chatId = chatId,
                    newestMessageId = maxOf(page?.newestMessageId ?: 0L, snapshot.messageId),
                    oldestMessageId = page?.oldestMessageId ?: snapshot.messageId,
                    complete = page?.complete ?: false,
                    cachedAtSeconds = currentTimeSeconds(),
                    files = files,
                ),
            )
        }.onFailure { SafeLog.w(TAG, "could not cache the uploaded file", it) }
    }

    private fun publishFiles(chatId: Long, files: List<FileSnapshot>) {
        _files.value = _files.value + (chatId to files)
        dispatch { it.onFilesChanged(chatId, files) }
    }

    private fun updateUpload(localId: String, transform: (UploadSnapshot) -> UploadSnapshot) {
        val current = _uploads.value[localId]
        val next = if (current == null) {
            transform(
                UploadSnapshot(
                    localId = localId,
                    chatId = 0,
                    fileName = "",
                    localPath = "",
                    transferredBytes = 0,
                    totalBytes = 0,
                    state = UploadState.QUEUED,
                    message = "",
                    messageId = 0,
                    remoteFileId = "",
                ),
            )
        } else {
            transform(current)
        }
        _uploads.value = _uploads.value + (localId to next)
        publishUploads()
    }

    private fun fileSizeOf(path: String): Long = fileSize(path)

    private fun mimeTypeOf(fileName: String): String = when {
        fileName.endsWith(".jpg", true) || fileName.endsWith(".jpeg", true) -> "image/jpeg"
        fileName.endsWith(".png", true) -> "image/png"
        fileName.endsWith(".heic", true) -> "image/heic"
        fileName.endsWith(".mov", true) -> "video/quicktime"
        fileName.endsWith(".mp4", true) -> "video/mp4"
        else -> ""
    }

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

enum class UploadState { QUEUED, UPLOADING, COMPLETED, FAILED, CANCELLED }

/**
 * One upload the shell can draw a progress bar for.
 *
 * [localId] is handed in by the caller rather than derived from the file, because the same file
 * may legitimately be sent twice and both transfers have to be distinguishable in the list.
 * [localPath] is echoed back so a failed row can be retried without asking the user to pick the
 * asset again.
 */
data class UploadSnapshot(
    val localId: String,
    val chatId: Long,
    val fileName: String,
    val localPath: String,
    val transferredBytes: Long,
    val totalBytes: Long,
    val state: UploadState,
    val message: String,
    /** Set only once the send completed: the message Telegram stored the file in. */
    val messageId: Long,
    val remoteFileId: String,
    /**
     * Pixel size and length, measured by the shell when the file was first staged.
     *
     * Kept so a retry sends the same photo/video metadata instead of zeroes. A retried photo with
     * no dimensions is stored as an unknown-size attachment, which loses its preview - the exact
     * symptom the user reported for normal uploads.
     */
    val width: Int = 0,
    val height: Int = 0,
    val durationSeconds: Int = 0
) {
    val isUploading: Boolean get() = state == UploadState.UPLOADING
    val isCompleted: Boolean get() = state == UploadState.COMPLETED
    val isFailed: Boolean get() = state == UploadState.FAILED

    /** 0.0 until TDLib reports a total size; otherwise the completed fraction in 0.0..1.0. */
    val fraction: Double
        get() = if (totalBytes <= 0L) {
            0.0
        } else {
            (transferredBytes.toDouble() / totalBytes.toDouble()).coerceAtMost(1.0)
        }
}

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
) {
    /**
     * Whether asking Telegram for a preview is worth a round trip.
     *
     * Derived rather than stored: the payload only ever exists for photos and videos, so a
     * document would spend a request to be told there is nothing. The shell reads this instead of
     * repeating the MIME check.
     */
    val wantsThumbnail: Boolean
        get() = mimeType.lowercase().let { it.startsWith("image/") || it.startsWith("video/") }
}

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

private fun IosDriveCache.CachedFile.toSnapshot(chatId: Long) = FileSnapshot(
    chatId = chatId,
    messageId = messageId,
    remoteFileId = remoteFileId,
    fileName = fileName,
    mimeType = mimeType,
    sizeBytes = sizeBytes,
    caption = caption,
    dateSeconds = dateSeconds
)

private fun RemoteDocument.toCached() = IosDriveCache.CachedFile(
    messageId = messageId,
    remoteFileId = remoteFileId,
    fileName = fileName,
    mimeType = mimeType,
    sizeBytes = sizeBytes,
    caption = caption,
    dateSeconds = dateSeconds,
    mediaKind = mediaKind.name,
)

private fun DriveSnapshot.toCached(countedAtSeconds: Long) = IosDriveCache.CachedDrive(
    chatId = chatId,
    title = title,
    documentCount = documentCount,
    photoPath = photoPath,
    countedAtSeconds = countedAtSeconds,
)

private fun IosDriveCache.CachedDrive.toSnapshot() = DriveSnapshot(
    chatId = chatId,
    title = title,
    documentCount = documentCount,
    photoPath = photoPath,
)


//
// Top-level factories. A Kotlin `companion object` member reaches Swift through the
// generated companion wrapper, whose exact spelling differs between Kotlin releases;
// a top-level function is exported as a stable `IosAppFacadeKt.` free function instead.
//
fun initialAuthSnapshot(): AuthSnapshot = AuthSnapshot.of(AuthStatus.UNINITIALIZED)

fun initialConnectionSnapshot(): ConnectionSnapshot = ConnectionSnapshot.WAITING_FOR_NETWORK
