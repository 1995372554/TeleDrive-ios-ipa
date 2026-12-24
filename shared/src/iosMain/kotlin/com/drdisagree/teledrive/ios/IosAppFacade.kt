package com.drdisagree.teledrive.ios

import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.core.crypto.CryptoKeys
import com.drdisagree.teledrive.core.crypto.EncryptedStream
import com.drdisagree.teledrive.core.crypto.PortableKeyBackupCodec
import com.drdisagree.teledrive.core.crypto.PortablePassphraseKdf
import com.drdisagree.teledrive.core.crypto.RootKeyCredentialCipher
import com.drdisagree.teledrive.core.crypto.RootKeyTdlibDatabaseKeyProvider
import com.drdisagree.teledrive.core.files.IosStorageDirectories
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.MessageChange
import com.drdisagree.teledrive.core.telegram.StorageChannel
import com.drdisagree.teledrive.core.telegram.TelegramAuthState
import com.drdisagree.teledrive.core.telegram.TelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramConnectionState
import com.drdisagree.teledrive.core.telegram.TelegramCredentials
import com.drdisagree.teledrive.core.telegram.TelegramDownloadEvent
import com.drdisagree.teledrive.core.telegram.TelegramException
import com.drdisagree.teledrive.core.telegram.TelegramMediaKind
import com.drdisagree.teledrive.core.telegram.TelegramProxy
import com.drdisagree.teledrive.core.telegram.ProxyLink
import com.drdisagree.teledrive.core.telegram.ProxyTestOutcome
import com.drdisagree.teledrive.core.telegram.TelegramUploadEvent
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.core.telegram.tdjson.CInteropTdJsonTransport
import com.drdisagree.teledrive.core.telegram.tdjson.TdJsonTelegramClient
import com.drdisagree.teledrive.core.telegram.tdjson.base64Encode
import com.drdisagree.teledrive.data.remote.telegram.IndexSnapshotFile
import com.drdisagree.teledrive.data.remote.telegram.PortableManifestCodec
import com.drdisagree.teledrive.data.remote.telegram.RemoteFileManifest
import com.drdisagree.teledrive.data.remote.telegram.RemoteFolderState
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
 *
 * The TDLib session key is the one secret that is NOT derived any more, because deriving it made a
 * root-key rotation indistinguishable from a lost account: see [tdlibDatabaseKeyBase64].
 */
class IosAppFacade(
    /** Base64 of the 32-byte Keychain root key; see [RootKeyMaterial] for why it is text. */
    rootKeyBase64: String,
    private val directories: IosStorageDirectories,
    clientVersion: String,
    /**
     * Base64 of the key TDLib's session database is encrypted with, kept in the Keychain beside the
     * root key.
     *
     * It used to be derived from [rootKeyBase64], which turned every root-key rotation into a forced
     * sign-out: TDLib cannot open a database with the wrong key, so a Keychain item that did not
     * survive a re-signed re-install took the authorized session with it even though the database
     * file itself was still on disk. Stored separately, the two rotations are independent - the root
     * key can be replaced without costing the account, and this key is never needed to read a sealed
     * file.
     */
    tdlibDatabaseKeyBase64: String = "",
    /**
     * The API id/hash Telegram last accepted, read from the Keychain by the shell.
     *
     * Passed in rather than only kept in the sealed file because that file is sealed under the root
     * key: when the key rotates the file becomes unreadable and the app asked for the pair again,
     * which is one of the steps of the sign-in flow the user is not supposed to see twice.
     */
    storedApiId: Int = 0,
    storedApiHash: String = "",
    /** The phone number last used, so a re-install opens the form prefilled instead of empty. */
    storedPhone: String = ""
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

        /**
         * How many messages one search of the full-drive scan asks for.
         *
         * The same page size the key-backup search uses: large enough that a thousand-file drive
         * is ten requests rather than a hundred, small enough that one answer stays cheap to decode
         * on a phone.
         */
        const val SCAN_PAGE_SIZE: Int = 100

        /**
         * Upper bound on the pages one scan may read, so a drive that grows during the walk still
         * ends: 200 pages is twenty thousand files, well past any drive that fits in a channel.
         */
        const val MAX_SCAN_PAGES: Int = 200

        /**
         * How many messages one head refresh asks for.
         *
         * Fifty is one screenful and change: the point is to confirm the newest rows and pick up
         * what another device added, not to page. Bigger pages cost the same search but more decode.
         */
        const val HEAD_PAGE_SIZE: Int = 50

        /**
         * How long a burst of updates is allowed to collect before one refresh runs.
         *
         * Uploading ten photos sends ten updates; refreshing on each would spend ten searches to
         * learn something one search answers.
         */
        const val HEAD_REFRESH_DELAY_MS: Long = 1_500L

        /** Lower-case hex digits, used to spell a random file id the way the JVM entities do. */
        const val HEX: String = "0123456789abcdef"

        /**
         * Suffix on the Telegram-side name of a sealed file.
         *
         * Matches the JVM transfer path's `"${entity.id}.tde"`. The same name is also why
         * [snapshotOf] strips it: a sealed row whose caption was lost should still read as `photo.jpg`
         * rather than `a1b2c3.tde`.
         */
        const val SEALED_SUFFIX: String = ".tde"

        /**
         * Stamped into the caption of the key backup message.
         *
         * The same marker the JVM build writes, and the reason it is matched by prefix: the backup
         * is found by caption as well as by name, so a backup whose file name was mangled by
         * another client is still recognised rather than uploaded a second time.
         */
        const val KEY_BACKUP_MARKER: String = "#teledrive-keybackup"

        /**
         * Shortest passphrase accepted for a backup.
         *
         * Eight characters, not twelve, is the floor the user asked for. It is still only a floor
         * that stops the flow accepting something typed by accident - that passphrase is the only
         * way back into every sealed file, and the 310,000 PBKDF2 iterations are what actually
         * carry the cost of guessing.
         */
        const val MIN_PASSPHRASE_LENGTH: Int = 8

        /** How deep a backup search goes before giving up; see [findKeyBackups]. */
        const val BACKUP_PAGE_SIZE: Int = 100
        const val BACKUP_MAX_PAGES: Int = 200

        /** Stamped into the caption of the folder index message; same value as the JVM build. */
        const val FOLDER_INDEX_MARKER: String = "#teledrive-folders"

        /**
         * How much a speed test pulls through a route.
         *
         * A route is judged by what a real Telegram file moves through it, so the test samples a
         * few seconds of a drive file that is not already on this device. Small files finish
         * before the sample does and would only measure the round trip again; very large ones
         * would waste the user's data, so the sample stops on its own and cancels the download.
         */
        const val SPEED_TEST_MIN_BYTES: Long = 300_000L
        const val SPEED_TEST_MAX_BYTES: Long = 30_000_000L
        const val SPEED_TEST_CONNECT_MILLIS: Long = 20_000L
        const val SPEED_TEST_SAMPLE_MILLIS: Long = 4_000L
    }

    private val secureRandom: SecureRandomSource = Arc4RandomSource

    private val rootKey: RootKeyMaterial =
        RootKeyMaterial.resolve(rootKeyBase64) { size -> secureRandom.nextBytes(size) }

    /**
     * The key this build would have derived for the session database before it became a stored
     * secret.
     *
     * Kept because an install that predates the separate field really does encrypt its database
     * with these bytes: deriving them again reproduces the same key, so that session opens exactly
     * as it did. Only the first launch after the upgrade takes this path - the answer is handed back
     * through [tdlibDatabaseKeyBase64ToPersist] and read from the Keychain from then on.
     */
    private val legacyDatabaseKey: ByteArray =
        RootKeyTdlibDatabaseKeyProvider(rootKey.bytes).databaseKey()

    private val databaseKeyMaterial: RootKeyMaterial = RootKeyMaterial.resolve(
        stored = tdlibDatabaseKeyBase64.trim().ifEmpty { legacyDatabaseKey.base64Encode() },
        randomBytes = { size -> secureRandom.nextBytes(size) },
    )

    /**
     * Non-null when the session key was not in the Keychain and had to be reconstructed; the shell
     * writes it back so the next root-key change cannot cost the account.
     */
    val tdlibDatabaseKeyBase64ToPersist: String? =
        if (tdlibDatabaseKeyBase64.trim().isEmpty()) databaseKeyMaterial.base64 else null

    /** The phone number the form should start with, or "" when this device has never signed in. */
    val rememberedPhone: String = storedPhone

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
        // Errors only. Every TDLib line at INFO went through the log callback into a file that is
        // opened, appended and closed once per line, and on an account with hundreds of chats the
        // sync emits tens of thousands of lines at launch - the callback was the reason startup
        // sat on "restoring" for minutes while every request timed out.
        transport.installLogHandler(CInteropTdJsonTransport.LOG_LEVEL_ERROR) { message ->
            SafeLog.w(TAG, "tdlib: " + message)
        }
    }


    /**
     * Kept because the shell's settings screen stores the Telegram API credentials through it. The
     * cipher is derived, not stored: same root key, same result, every launch.
     */
    val credentialCipher: RootKeyCredentialCipher =
        RootKeyCredentialCipher(rootKey.bytes) { size -> secureRandom.nextBytes(size) }

    // ---- encryption -------------------------------------------------------------------------
    //
    // The pieces below mirror the JVM wiring one for one, with the platform-specific halves
    // swapped out. What they must produce is not "equivalent-looking" output but byte-identical
    // output: a caption or container written here has to open on Android and the desktop build,
    // so every parameter is taken from the shared classes rather than restated.

    /**
     * Per-purpose keys, wrapped under the root key and stored one file each.
     *
     * Shared by the caption codec and the file crypto: a caption sealed under the content key can
     * only be read back with the same key, so both have to resolve it through this one repository.
     */
    private val wrappedKeys: IosWrappedKeyRepository = IosWrappedKeyRepository(directories, credentialCipher)

    /** The container format itself; stateless, and the single source of every constant. */
    private val encryptedStream: EncryptedStream = EncryptedStream()

    /** Captions: `td1:` plain JSON, or `tde1:` sealed JSON. Same two prefixes as the JVM codec. */
    private val manifestCodec: PortableManifestCodec =
        PortableManifestCodec(encryptedStream, wrappedKeys) { size -> secureRandom.nextBytes(size) }

    /** Streaming seal/open for payloads far too large for a `ByteArray`. */
    private val fileCrypto: IosFileCrypto = IosFileCrypto(encryptedStream)

    /** PBKDF2 over the pure-Kotlin SHA-256, for the passphrase backup. */
    private val passphraseKdf: PortablePassphraseKdf =
        PortablePassphraseKdf { size -> secureRandom.nextBytes(size) }

    private val keyBackupCodec: PortableKeyBackupCodec =
        PortableKeyBackupCodec(passphraseKdf, encryptedStream) { size -> secureRandom.nextBytes(size) }

    /** The user's three switches, including whether encryption is even permitted to run. */
    private val settings: IosSettings = IosSettings(directories)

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
        databaseKey = databaseKeyMaterial.bytes,
        // The client appends "tdlib-db" and "tdlib-files" itself, so it wants the app root.
        filesDirectory = directories.root.toString(),
        clientVersion = clientVersion,
        // The engine streams downloads itself, but it asks this hook for the bytes of a file whose
        // path TDLib reports. Answering null here made every preview empty: fetchThumbnail resolved
        // the right file id, downloaded it, then read nothing back and returned null.
        readFile = { path -> readBytes(path) },
        // Kept apart, not deleted: TDLib asks for this when the database was written under a key
        // this install no longer has, and the file it wants gone is the only copy of an authorized
        // account. Moving it aside lets the app start a new session without destroying the old one.
        wipeDatabaseDirectory = { directory -> movePathAside(directory) },
    )

    // ---- observable state -----------------------------------------------------------------

    /**
     * Everything the shell can show without waiting for Telegram.
     *
     * Read synchronously on the main thread by the shell at launch: opening the list from disk is
     * what removes the blank pause, and the network answer only has to correct it afterwards.
     */
    private val cache = IosDriveCache(directories)

    /**
     * The files this device has already downloaded, so reopening a drive does not offer to fetch
     * them again.
     *
     * Kept apart from [cache] on purpose: the drive cache is what the channel says and is dropped
     * whenever the user refreshes the listing, while a saved file stays saved across that refresh.
     */
    private val downloads = IosDownloadHistory(directories)

    /**
     * When this device moved a message to the trash.
     *
     * The caption carries the same stamp, so a file trashed here is trashed elsewhere too; this file
     * only answers for rows the caption cannot speak for - a cached page served before the channel is
     * read again, or a file whose caption predates manifests.
     */
    private val trashIndex = IosTrashIndex(directories)

    /**
     * The uploads that already ended, so a failure survives closing the panel or relaunching.
     *
     * Written from [updateUpload], which is the one place an upload reaches a terminal state, so
     * nothing can finish without being recorded.
     */
    private val uploadRecords = IosUploadHistory(directories)

    /**
     * The drive index, which turns "list this channel" into one download.
     *
     * Telegram has no enumerate call, so a drive is normally read a screenful at a time and a large
     * one needs dozens of searches before the list is whole. The JVM build writes a snapshot of the
     * whole drive into the channel for exactly that reason and reads it back instead; the format is
     * shared (`IndexSnapshotFile` in commonMain), so a drive indexed by Android opens here in one
     * request, and one indexed here opens there.
     *
     * Optional by design: when there is no index, or it cannot be read, the paging path below is
     * unchanged and still correct.
     */
    private val index = IosIndexSnapshot(directories, client, ::isInternalDocument)

    /**
     * Local renames and empty groups only.
     *
     * The groups themselves are read from the manifests already in the channel, so this holds
     * nothing that could not be reconstructed: lose the file and every group a file belongs to is
     * still there. What would be lost is a rename or an empty group the user made on this device.
     */
    private val fileGroups = IosFileGroups(directories)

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

    /**
     * How far the full index scan of each drive has got, keyed by chat id.
     *
     * Separate from [_files] because it answers a different question: the list says what is known
     * so far, this says whether "so far" is still growing. The shell polls it while a scan runs and
     * shows the count, so a drive of thousands does not sit behind an unexplained spinner.
     */
    private val _indexScans = MutableStateFlow<Map<Long, IndexScanSnapshot>>(emptyMap())

    /**
     * True while a drive scan is talking to Telegram.
     *
     * Startup asks for a refresh from more than one place - the drive list's task, the discovery
     * retry, and the list's own refresh - and each request used to start its own account scan.
     * Three in parallel against a thousand chats is what produced four "Timed out after 30s
     * waiting for getChats" lines in the same second and a startup screen that never settled.
     * A second request now simply joins whatever is already running.
     *
     * Plain field rather than an atomic: everything that reads or writes it runs on [scope], which
     * is the main dispatcher.
     */
    private var drivesRefreshRunning = false

    /**
     * Drives whose message changes are already being listened to.
     *
     * One collector per drive, added the first time that drive is shown. Telegram pushes a single
     * message update for a file another device uploaded, which is enough to refresh that one row;
     * without this the list only learned about new files by walking the whole channel again.
     */
    private val watchedChats = mutableSetOf<Long>()

    /** Debounced head refreshes, one per drive, keyed by chat id. */
    private val pendingHeadRefresh = mutableMapOf<Long, Job>()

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
        // Every drive that reaches the screen gets a change listener, so a file added from another
        // client arrives as one row instead of as a reason to walk the channel again.
        list.forEach { drive -> watchDrive(drive.chatId) }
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
        // Earlier builds kept thumbnails in NSCachesDirectory, which the system may empty at any
        // time. Copy what is still there into the persistent directory once, so an update keeps
        // the previews it already had.
        if (fileExists(directories.legacyThumbnails)) {
            scope.launch {
                runCatching {
                    makeDirectory(directories.thumbnails)
                    copyFilesIfMissing(directories.legacyThumbnails, directories.thumbnails)
                }.onFailure { SafeLog.w(TAG, "could not move the old thumbnail cache", it) }
            }
        }
        // Downloads used to live in Documents. This container replaces that folder together with
        // the app while the library survives, so the history kept naming files that were gone on
        // the next install. Rename what is left into the persistent directory before anything
        // reads the history - a rename costs no bytes and finishes before the first load().
        if (fileExists(directories.legacyDownloads)) {
            runCatching { moveLegacyDownloads() }
                .onFailure { SafeLog.w(TAG, "could not move the old downloads", it) }
        }
        // A staging container left by a previous process is never needed again: an upload cannot
        // survive a relaunch, so this is the one place they can be cleared for free.
        settings.takeStagingLeftovers().forEach { path ->
            runCatching { removeFile(path) }
        }
        client.engine.start()
        val stored = loadStoredCredentials()
        if (stored == null) {
            SafeLog.d(TAG, "start: no stored credentials yet")
            return
        }
        scope.launch {
            // The replay has to come first: the TDLib instance only exists once the client has
            // sent its first request (the version probe inside start). An addProxy sent before
            // that is never answered - it sat on its 30 s timeout with the app showing
            // "正在恢复会话…" the whole time. Queued behind the replay it answers at once and is
            // still in place before the connection carries any traffic.
            runCatching { client.start(stored) }
                .onFailure { SafeLog.e(TAG, "start: replaying credentials failed", it) }
            applyStoredProxyOnLaunch()
        }
    }

    /** Stops TDLib cleanly; the engine drains its receive loop so the session database closes. */
    fun shutdown(onDone: () -> Unit) {
        scope.launch {
            runCatching { client.engine.close() }
            onDone()
        }
    }

    /**
     * Moves files an earlier build saved under `documents/TeleDrive` into the persistent
     * downloads directory.
     *
     * Names are kept exactly as they were: a [DownloadRecord] stores only the name and rebuilds
     * the path from the directory, so a file arriving under its old name is found again without
     * touching the history. A file already present at the destination wins and the leftover is
     * dropped.
     */
    private fun moveLegacyDownloads() {
        val from = directories.legacyDownloads
        val to = directories.downloads
        makeDirectory(to)
        for (name in listFileNames(from)) {
            val source = "$from/$name"
            val target = "$to/$name"
            if (fileExists(target)) {
                runCatching { removeFile(source) }
                continue
            }
            if (!moveFile(source, target)) {
                SafeLog.w(TAG, "could not move an old download: $name")
            }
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
            if (failure == null) scope.launch { applyStoredProxyOnLaunch() }
            val message = failure?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /** True when an API id/hash pair survives from an earlier launch. */
    fun hasStoredCredentials(): Boolean = loadStoredCredentials() != null

    /**
     * `"<apiId>\n<apiHash>"` when the shell should write the pair into the Keychain, else null.
     *
     * The sealed file is still written - it is what actually drives the replay - but it is sealed
     * under the root key, and the Keychain copy is what survives that key being replaced. The shell
     * reads this after every call and stores it; Kotlin never talks to the Keychain itself, because
     * the Security framework is not reachable from Kotlin/Native without another cinterop.
     */
    val credentialsToPersist: String?
        get() = pendingApiCredentials

    /** The phone number the shell should write into the Keychain, once one has been submitted. */
    val phoneToPersist: String?
        get() = pendingPhoneNumber

    private var pendingApiCredentials: String? = null
    private var pendingPhoneNumber: String? = null
    private var pendingPassword: String? = null

    /** The pair the shell read back out of the Keychain before this facade was built. */
    private val keychainCredentials: TelegramCredentials? =
        if (storedApiId > 0 && storedApiHash.isNotBlank()) {
            TelegramCredentials(apiId = storedApiId, apiHash = storedApiHash.trim())
        } else {
            null
        }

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
            pendingApiCredentials = credentials.apiId.toString() + "\n" + credentials.apiHash
            SafeLog.d(TAG, "stored api credentials for the next launch")
        }.onFailure { SafeLog.e(TAG, "could not store api credentials", it) }
    }

    /**
     * The pair to replay: the sealed file first, then the Keychain copy.
     *
     * The Keychain fallback is the whole point of keeping a second copy. The sealed file is
     * encrypted with a key derived from the root key, so replacing that key - which happens when the
     * Keychain item does not survive a re-signed install - turned an authorized session into a
     * sign-in screen even though TDLib still had the account. Reading the pair back from the
     * Keychain rewrites the sealed file under the new key and the replay proceeds as before.
     */
    private fun loadStoredCredentials(): TelegramCredentials? =
        readSealedCredentials() ?: keychainCredentials?.also { healed ->
            SafeLog.d(TAG, "loadStoredCredentials: re-sealing the Keychain pair")
            storeCredentials(healed)
        }

    private fun readSealedCredentials(): TelegramCredentials? = runCatching {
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
            // Remembered before the call, not after: the number is worth keeping even when TDLib
            // rejects it, because a rejected number is exactly when the user has to type another one.
            pendingPhoneNumber = phoneNumber
            // setAuthenticationPhoneNumber is only valid in authorizationStateWaitPhoneNumber.
            // The shell submits credentials and the number back to back, and the round trip that
            // walks TDLib from waitTdlibParameters to waitPhoneNumber has to finish first or TDLib
            // rejects the number with a 400.
            // Generous: a first launch on a big account can spend well over half a minute opening
            // the encrypted database before TDLib answers the handshake. Timing out there and
            // telling the user to check api_id/api_hash was pointing at the wrong thing.
            val reached = withTimeoutOrNull(120.seconds) {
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
        unitCall(onResult) {
            client.submitPassword(password)
            // Only once Telegram accepted it: a typo must not become the saved password.
            pendingPassword = password
        }

    /**
     * The two-step password Telegram accepted, for the shell to put in the Keychain.
     *
     * It is not kept for the next sign-in to fill in silently - the code that arrives by SMS is
     * never stored at all - but a returning user who cannot remember which password this account
     * uses is exactly who a "sign in with the saved account" button is for.
     */
    val passwordToPersist: String?
        get() = pendingPassword

    /** Drops the in-memory copy; the Keychain copy is the shell's to keep or delete. */
    fun clearPendingPassword() {
        pendingPassword = null
    }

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
            // Remembered on every successful read, not only at sign-in: a display name or username
            // can change on the server, and the record is what the shell shows while Telegram has
            // not answered yet.
            if (user != null) {
                settings.setAccount(
                    AccountPayload(
                        userId = user.id,
                        firstName = user.firstName,
                        lastName = user.lastName,
                        username = user.username,
                        phoneNumber = user.phoneNumber,
                    ),
                )
            }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(user, message) }
        }
    }

    /**
     * The account stored on this device, for the shell to show before any network answer.
     *
     * Null on a device nobody has signed in on. Read synchronously from the settings file, so a
     * launch screen can name the account in the same frame it appears rather than after a request.
     */
    fun cachedAccount(): AccountPayload? = settings.account()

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
        if (drivesRefreshRunning) {
            deliver { onResult(null) }
            return
        }
        drivesRefreshRunning = true
        scope.launch {
            try {
                // `client` is the concrete client, and an override cannot carry a default value, so
                // the parameter is spelled out. `null` means "recount everything", which is what
                // this uncached entry point is for.
                val result = runCatching { client.listStorageChannels(chatIds, recountChatIds = null) }
                result.getOrNull()?.let { list -> publishDrives(list.map { it.toSnapshot() }) }
                val message = result.exceptionOrNull()?.message
                deliver { onResult(message) }
            } finally {
                drivesRefreshRunning = false
            }
        }
    }

    fun refreshDrives(onResult: (String?) -> Unit) {
        if (drivesRefreshRunning) {
            deliver { onResult(null) }
            return
        }
        drivesRefreshRunning = true
        scope.launch {
            try {
                val result = runCatching { client.listStorageChannels(emptyList(), recountChatIds = null) }
                result.getOrNull()?.let { list -> publishDrives(list.map { it.toSnapshot() }) }
                val message = result.exceptionOrNull()?.message
                deliver { onResult(message) }
            } finally {
                drivesRefreshRunning = false
            }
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
        // A scan already running will publish the same list when it finishes, so a second caller
        // only needs to be told it is under way. Returning success without starting anything is
        // what keeps startup down to one scan of the account.
        if (drivesRefreshRunning) {
            deliver { onResult(null) }
            return
        }
        drivesRefreshRunning = true

        scope.launch {
            try {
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
            } finally {
                drivesRefreshRunning = false
            }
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

    /**
     * Renames a drive's channel and reflects the new title in the published list.
     *
     * The republish is what the shell sees: `renameStorageChannel` succeeds on the server, but
     * nothing else would tell an already-rendered list that its title changed, and the row would
     * keep the old name until a full refresh - a rename that looks like it did nothing.
     */
    fun renameDrive(chatId: Long, label: String, onResult: (String?) -> Unit) {
        val clean = label.trim()
        if (clean.isEmpty()) {
            deliver { onResult("Enter a name for the drive.") }
            return
        }
        unitCall(onResult) {
            // The client returns the title it actually set, which carries the drive prefix and may
            // differ from what was typed; publishing the typed string would show a name that is
            // not the channel's.
            val applied = client.renameStorageChannel(chatId, clean)
            publishDrives(_drives.value.map { if (it.chatId == chatId) it.copy(title = applied) else it })
        }
    }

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

    // ---- settings and the key backup ------------------------------------------------------

    /**
     * The encryption screen's current state.
     *
     * [keyBackupCreated] is reported separately from the switch on purpose: the shell has to be
     * able to show "encryption is off" and "there is no backup yet" as two different things, and
     * the second one is the reason the first cannot be turned on.
     */
    fun settingsSnapshot(): SettingsSnapshot = SettingsSnapshot(
        encryptFiles = settings.encryptFiles(),
        keyBackupCreated = settings.keyBackupCreated(),
        backupChatId = settings.backupChatId(),
        backupChatTitle = driveTitleOf(settings.backupChatId()),
        hasContentKey = wrappedKeys.exists(CryptoKeys.CONTENT),
        rootKeyWasRecreated = rootKey.wasRecreated,
        prefetchNeighbors = settings.prefetchNeighbors(),
    )

    /**
     * Whether the viewer may fetch the media beside the one on screen.
     *
     * Stored, not guessed: the trade is real in both directions - swiping into an unloaded photo is
     * what makes a viewer feel slow, and a page of large videos is what makes a phone bill spike.
     */
    fun setPrefetchNeighbors(enabled: Boolean, onResult: (String?) -> Unit) {
        settings.setPrefetchNeighbors(enabled)
        deliver { onResult(null) }
    }

    /**
     * Turns sealing of new uploads on or off.
     *
     * Refuses to enable without a backup, with a message rather than a silent no-op: the whole
     * feature is a trap otherwise, because the content key is wrapped under a per-device root key,
     * so a lost or replaced phone would leave every sealed file permanently unreadable. The JVM
     * build enforces the same rule; matching it here keeps a drive sealed on one client readable on
     * the other.
     *
     * Disabling is always allowed. Existing files stay sealed - this switch only decides what the
     * next upload does - so a user who turns it off does not silently lose access to what is
     * already there.
     */
    fun setEncryptFiles(enabled: Boolean, onResult: (String?) -> Unit) {
        if (enabled && (!settings.keyBackupCreated() || settings.backupChatId() == 0L)) {
            deliver {
                onResult(
                    "Choose a channel for the key backup and create it first. Without a backup, " +
                        "a sealed file could never be opened again on this or any other device."
                )
            }
            return
        }
        settings.setEncryptFiles(enabled)
        deliver { onResult(null) }
    }

    /**
     * Picks the channel that will hold the key backup.
     *
     * Choosing is a separate step from writing: the user asked to pick the channel up front, so the
     * app must be able to hold a choice before any backup exists. Turning encryption on still
     * requires an actual backup - this only decides where it goes.
     */
    fun setBackupChat(chatId: Long, onResult: (String?) -> Unit) {
        if (chatId == 0L) {
            deliver { onResult("Pick a channel for the key backup.") }
            return
        }
        settings.setBackupChatId(chatId)
        deliver { onResult(null) }
    }

    /** The channel title for a drive id, or empty when the drive list has not loaded it. */
    private fun driveTitleOf(chatId: Long): String =
        _drives.value.firstOrNull { it.chatId == chatId }?.title.orEmpty()

    /**
     * Every key backup file in a channel.
     *
     * Scanned in full - not just the newest page - because the point is to stop a second backup
     * being written while an older one is still there. Two backups in one channel is the state that
     * makes restore a coin flip: the passphrase that works depends on which file the lookup returns
     * first.
     *
     * A backup that cannot be read is still listed, flagged by size zero, so the user can delete a
     * broken one instead of being blocked by a file the app refuses to acknowledge.
     */
    fun scanKeyBackups(chatId: Long, onResult: (List<KeyBackupEntry>?, String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val target = if (chatId != 0L) chatId else selectedBackupChatId()
                // A plain loop rather than map: each entry downloads its blob to read the hint, and
                // downloading one after another keeps that work off the caller's back instead of
                // firing them all at once against the same connection.
                val found = mutableListOf<KeyBackupEntry>()
                for (document in findKeyBackups(target)) {
                    found += KeyBackupEntry(
                        chatId = target,
                        messageId = document.messageId,
                        remoteFileId = document.remoteFileId,
                        fileName = document.fileName,
                        sizeBytes = document.sizeBytes,
                        dateSeconds = document.dateSeconds,
                        hint = runCatching { readBackupHint(document) }.getOrNull().orEmpty(),
                    )
                }
                found
            }
            val list = result.getOrNull()
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(list, message) }
        }
    }

    /** Removes one key backup message, so a stale one cannot shadow the current key. */
    fun deleteKeyBackup(chatId: Long, messageId: Long, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching { client.deleteMessages(chatId, listOf(messageId)) }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Writes a passphrase-protected copy of the content key into the drive.
     *
     * The sequence follows the JVM implementation exactly, because the file it writes has to be
     * restorable by the Android and desktop builds: existing backup first, refuse if this device
     * has no key to put in it, then remove the old message, then upload the new blob with its
     * marker caption. Leaving two backups behind would mean the next restore could pick the older
     * key and report a wrong passphrase.
     *
     * The blob is built in memory - it is a few dozen bytes - but written through a staging file
     * because the upload path takes a path. It is removed in `finally`; the drive copy is the one
     * that matters.
     */
    fun createKeyBackup(passphrase: String, hint: String, onResult: (String?) -> Unit) {
        if (passphrase.isEmpty()) {
            deliver { onResult("The passphrase cannot be empty.") }
            return
        }
        scope.launch {
            val result = runCatching {
                require(passphrase.length >= MIN_PASSPHRASE_LENGTH) {
                    "Use at least $MIN_PASSPHRASE_LENGTH characters. This passphrase is the only " +
                        "way back into your encrypted files."
                }
                val chatId = selectedBackupChatId()
                require(chatId != 0L) { "Pick a channel for the key backup first." }
                // The scan is deliberately before getOrCreate: minting a fresh key here would
                // produce a backup that cannot open files the old key sealed, while looking to the
                // user like a successful save.
                val existing = findKeyBackups(chatId)
                require(existing.isEmpty() || wrappedKeys.exists(CryptoKeys.CONTENT)) {
                    "This channel already holds a key backup and this device has no key for it. " +
                        "Restore that backup with its passphrase first - files sealed with the " +
                        "old key cannot be opened with a new one."
                }

                val contentKey = wrappedKeys.getOrCreate(CryptoKeys.CONTENT)
                val blob = keyBackupCodec.encode(
                    contentKey,
                    passphrase.toCharArray(),
                    hint.trim().takeIf { it.isNotEmpty() },
                )

                // Every earlier copy goes, not just the newest: a channel with two backups makes
                // the next restore depend on which one the lookup happens to read first.
                existing.forEach { client.deleteMessages(chatId, listOf(it.messageId)) }

                val stagingDir = directories.datastore + "/staging"
                makeDirectory(stagingDir)
                val staging = "$stagingDir/" + PortableKeyBackupCodec.BACKUP_FILE_NAME
                try {
                    writeBytes(staging, blob)
                    client.uploadDocument(
                        chatId = chatId,
                        localPath = staging,
                        fileName = PortableKeyBackupCodec.BACKUP_FILE_NAME,
                        mimeType = "application/octet-stream",
                        caption = KEY_BACKUP_MARKER,
                    ).collect { event ->
                        if (event is TelegramUploadEvent.Completed) Unit
                    }
                } finally {
                    removeFile(staging)
                }
                settings.setKeyBackupCreated(true)
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Replaces this device's content key with the one in the channel's backup.
     *
     * A wrong passphrase is reported as its own message, not as a generic failure: the two cases
     * (bad passphrase, no backup) need different advice, and telling somebody their passphrase is
     * wrong when the file simply is not there would send them looking for a typo that is not there.
     *
     * A successful restore also marks the backup as created here. That is not a guess - the channel
     * demonstrably holds one - and without it the encryption switch would stay locked on a fresh
     * install whose key had just been recovered.
     */
    fun restoreKeyBackup(passphrase: String, onResult: (String?) -> Unit) {
        if (passphrase.isEmpty()) {
            deliver { onResult("Enter the passphrase you saved with the backup.") }
            return
        }
        scope.launch {
            val result = runCatching {
                val blob = downloadKeyBackup()
                    ?: error("This channel has no key backup to restore.")
                val key = keyBackupCodec.decode(blob, passphrase.toCharArray())
                    ?: error("That passphrase did not open the backup. Check it and try again.")
                wrappedKeys.store(CryptoKeys.CONTENT, key)
                settings.setKeyBackupCreated(true)
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * The passphrase reminder stored in the backup, or empty when there is none.
     *
     * Read without the passphrase: the hint is plaintext by design, so the restore screen can show
     * it before asking for anything. That also means it must never contain the passphrase itself,
     * which is why the create screen warns about it.
     */
    fun loadKeyBackupHint(onResult: (String?, String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val blob = downloadKeyBackup()
                    ?: error("This channel has no key backup.")
                keyBackupCodec.readInfo(blob)?.hint.orEmpty()
            }
            val hint = result.getOrNull()
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(hint, message) }
        }
    }

    /**
     * Writes the backup file into the app's Documents folder for the user to keep elsewhere.
     *
     * The blob is already passphrase-sealed, so the file on disk is exactly as safe as the copy in
     * Telegram - no extra wrapping is added, and none is claimed. Returns the path so the shell can
     * hand it to a share sheet or the Files exporter.
     */
    fun exportKeyBackup(onResult: (String?, String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val blob = downloadKeyBackup()
                    ?: error("This channel has no key backup to export.")
                makeDirectory(directories.downloads)
                val target = uniquePath(directories.downloads, PortableKeyBackupCodec.BACKUP_FILE_NAME)
                writeBytes(target, blob)
                target
            }
            val path = result.getOrNull()
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(path, message) }
        }
    }

    /**
     * Writes the log into Documents so the user can share it off the device.
     *
     * The log is the only evidence a silent failure leaves. A sealed upload TDLib refuses produces
     * no message in the channel and, once the row is retried or the app relaunches, no row either -
     * so without this file there is nothing to read and every explanation is a guess.
     *
     * The header repeats the switches and counters that decide which code path an upload takes.
     * The same log lines mean different things depending on them: "sending as document" is normal
     * when encryption is on and suspicious when it is off, and an empty channel can be a rejected
     * send or a send that never started.
     */
    /**
     * The last [maxChars] characters of the log this process is writing, for the in-app viewer.
     *
     * The file is capped and only the tail is meaningful, so the shell asks for a tail rather than
     * the whole file: an account syncing a large library can fill the cap in minutes.
     */
    fun readLogTail(maxChars: Int): String =
        (SafeLog.sink as? IosFileLogSink)?.readTail(maxChars).orEmpty()

    fun exportLogs(onResult: (String?, String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                makeDirectory(directories.documents)
                val stamp = currentTimeSeconds()
                val target = uniquePath(directories.documents, "teledrive-logs-$stamp.log")
                val sink = SafeLog.sink as? IosFileLogSink
                    ?: error("The log sink is not installed.")
                val copied = sink.exportTo(target, logHeader(stamp))
                SafeLog.d(TAG, "exported $copied log bytes to $target")
                target
            }
            val path = result.getOrNull()
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(path, message) }
        }
    }

    /**
     * The preamble of an exported log.
     *
     * Deliberately contains no file paths from the user's library and no credentials: the file is
     * meant to be handed to someone else, and a log that leaks which photos exist is worse than a
     * log that is slightly harder to read.
     */
    private fun logHeader(stamp: Long): String = buildString {
        append("# TeleDrive iOS log export\n")
        append("# taken at: ").append(stamp).append('\n')
        append("# container: ").append(directories.root).append('\n')
        val snapshot = runCatching { settingsSnapshot() }.getOrNull()
        if (snapshot == null) {
            append("# settings: unavailable\n")
        } else {
            // The encryption gate is encryptFiles && keyBackupCreated; printing both is what lets a
            // reader tell "the switch was off" apart from "the switch was on but nothing was sealed".
            append("# encryptFiles: ").append(snapshot.encryptFiles).append('\n')
            append("# keyBackupCreated: ").append(snapshot.keyBackupCreated).append('\n')
            append("# hasContentKey: ").append(snapshot.hasContentKey).append('\n')
            append("# backupChatId: ").append(snapshot.backupChatId).append('\n')
            append("# rootKeyWasRecreated: ").append(snapshot.rootKeyWasRecreated).append('\n')
        }
        append("# drives: ").append(_drives.value.size).append('\n')
        append("# cachedFiles: ").append(_files.value.values.sumOf { it.size }).append('\n')
        append("# uploads in flight: ").append(_uploads.value.size).append('\n')
        append("# downloads in flight: ").append(_downloads.value.size).append('\n')
        // The two counts below are the quickest way to see a download history that lost its files
        // again: a record count that drops while the directory still holds pictures points at the
        // path check, not at the download itself.
        append("# saved downloads: ").append(listFileNames(directories.downloads).size).append('\n')
        append("# download records: ").append(downloads.load().size).append('\n')
        // Says plainly that an early failure may be missing, so a reader does not conclude "this
        // never happened" from absence alone.
        append("# note: the on-device log is capped at 2 MiB; older lines are dropped\n")
        append("---- log ----\n")
    }

    /**
     * Loads a backup file the user picked and restores it as the content key.
     *
     * The file is validated by its own magic and iteration count before the passphrase is used, so a
     * wrong file is reported as a wrong file rather than as a wrong passphrase. Importing never
     * writes to the channel: the user asked for a restore, not for a second backup to appear.
     */
    fun importKeyBackup(path: String, passphrase: String, onResult: (String?) -> Unit) {
        if (passphrase.isEmpty()) {
            deliver { onResult("Enter the passphrase you saved with the backup.") }
            return
        }
        scope.launch {
            val result = runCatching {
                val blob = readBytes(path) ?: error("That file could not be read.")
                require(keyBackupCodec.readInfo(blob) != null) {
                    "That file is not a TeleDrive key backup."
                }
                val key = keyBackupCodec.decode(blob, passphrase.toCharArray())
                    ?: error("That passphrase did not open the backup. Check it and try again.")
                wrappedKeys.store(CryptoKeys.CONTENT, key)
                settings.setKeyBackupCreated(true)
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * The channel the backup lives in, as chosen by the user.
     *
     * Choosing up front is the whole point: falling back to whichever drive happens to be the
     * account's storage chat meant the backup could land in a channel the user never picked, and
     * then be invisible after they deleted that drive.
     */
    private suspend fun selectedBackupChatId(): Long {
        val chosen = settings.backupChatId()
        if (chosen != 0L && client.chatExists(chosen) == true) return chosen
        // The chosen channel is gone, or none was chosen yet: ask the engine once and adopt the
        // answer so the user is not stuck on a screen demanding something they cannot select.
        val known = settings.storageChatId()
        val chatId = client.ensureStorageChat(known.takeIf { it != 0L })
        if (chatId != known) settings.setStorageChatId(chatId)
        return chatId
    }

    /**
     * Every backup message in a channel.
     *
     * Paging is bounded rather than exhaustive, but the bound is high enough to see a whole channel:
     * a backup is a few dozen bytes and the app writes at most one per save, so two hundred pages of
     * a hundred messages is already far past anything real, while stopping a corrupted listing from
     * turning into an endless scan.
     */
    private suspend fun findKeyBackups(chatId: Long): List<RemoteDocument> {
        val found = mutableListOf<RemoteDocument>()
        var fromMessageId = 0L
        var pages = 0
        while (pages++ < BACKUP_MAX_PAGES) {
            val page = client.fetchDocuments(chatId, fromMessageId, BACKUP_PAGE_SIZE)
            found += page.documents.filter {
                it.fileName == PortableKeyBackupCodec.BACKUP_FILE_NAME ||
                    it.caption.startsWith(KEY_BACKUP_MARKER)
            }
            if (page.nextFromMessageId == 0L) break
            fromMessageId = page.nextFromMessageId
        }
        return found.sortedByDescending { it.messageId }
    }

    /** The plaintext hint inside one backup message, or null when it cannot be read. */
    private suspend fun readBackupHint(document: RemoteDocument): String? =
        downloadedBytes(document)?.let { keyBackupCodec.readInfo(it)?.hint }

    /**
     * Downloads and reads the newest backup blob.
     *
     * Null means "no backup in the channel", which the callers turn into advice; a failure to read
     * the bytes after a successful download is an error instead, because those are different
     * problems and only one of them is the user's to fix.
     */
    private suspend fun downloadKeyBackup(): ByteArray? {
        val document = findKeyBackups(selectedBackupChatId()).firstOrNull() ?: return null
        return downloadedBytes(document)
            ?: error("the key backup is larger than this device will read")
    }

    private suspend fun downloadedBytes(document: RemoteDocument): ByteArray? {
        var localPath: String? = null
        client.downloadDocument(document.remoteFileId).collect { event ->
            if (event is TelegramDownloadEvent.Completed) localPath = event.localPath
        }
        val path = localPath ?: return null
        return readBytes(path)
    }

    // ---- proxy ----------------------------------------------------------------------------

    /**
     * The proxy screen's current state.
     *
     * [configured] is separate from [enabled] because the two answer different questions: a saved
     * route the user has switched off is still worth showing and editing, while an empty one has
     * nothing to edit. Collapsing them would make the screen look identical whether the user had
     * never entered a route or had deliberately disabled one.
     */
    fun proxySnapshot(): ProxySnapshot {
        val stored = settings.proxy()
        return ProxySnapshot(
            configured = stored != null,
            enabled = stored?.enabled ?: false,
            type = stored?.type.orEmpty(),
            host = stored?.host.orEmpty(),
            port = stored?.port ?: 0,
            username = stored?.username.orEmpty(),
            hasPassword = !stored?.password.isNullOrBlank(),
            hasSecret = !stored?.secret.isNullOrBlank(),
        )
    }

    /**
     * Saves a route and applies it immediately.
     *
     * The credentials are nullable on purpose, and the three states each mean something different:
     * `null` keeps whatever is stored, `""` clears it, and any other value replaces it. Without that
     * distinction the form would have to resend the stored password to avoid erasing it - which
     * means holding it in plaintext in a SwiftUI `@State` - or wipe it every time the user edited
     * only the host.
     *
     * Applying is part of saving, not a separate step the shell could forget: a route that is
     * stored but never handed to TDLib is the state where the app looks configured and still fails
     * to connect, which is the hardest kind of bug to explain to a user.
     */
    fun saveProxy(
        type: String,
        host: String,
        port: Int,
        username: String,
        password: String?,
        secret: String?,
        onResult: (String?) -> Unit
    ) {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) {
            deliver { onResult("Enter the proxy server address.") }
            return
        }
        if (port !in ProxyLink.MIN_PORT..ProxyLink.MAX_PORT) {
            deliver { onResult("The port must be between 1 and 65535.") }
            return
        }
        // Only credentials that belong to the same route are carried over; switching a SOCKS5 entry
        // to MTPROTO must not quietly keep a password the new type cannot use.
        val stored = settings.proxy()
        val sameRoute = stored != null && stored.host == trimmedHost &&
            stored.port == port && stored.type == type
        val effectivePassword = password ?: stored?.password?.takeIf { sameRoute }.orEmpty()
        val effectiveSecret = secret ?: stored?.secret?.takeIf { sameRoute }.orEmpty()

        val payload = ProxyPayload(
            type = type,
            host = trimmedHost,
            port = port,
            username = username.trim(),
            password = effectivePassword,
            secret = effectiveSecret,
            enabled = true,
        )
        if (payload.toProxy() == null) {
            deliver { onResult("That is not a proxy type TeleDrive can dial.") }
            return
        }
        scope.launch {
            settings.setProxy(payload)
            val failure = applyProxyAndReport()
            deliver { onResult(failure) }
        }
    }

    /**
     * Turns the saved route on or off.
     *
     * Disabling calls `disableProxy` rather than deleting the entry, so the host and credentials
     * survive a temporary switch-off - the same reason the JVM build keeps saved proxies.
     */
    fun setProxyEnabled(enabled: Boolean, onResult: (String?) -> Unit) {
        if (enabled && settings.proxy() == null) {
            deliver { onResult("Save a proxy before turning it on.") }
            return
        }
        scope.launch {
            settings.setProxyEnabled(enabled)
            val failure = applyProxyAndReport()
            deliver { onResult(failure) }
        }
    }

    /** Forgets the saved route and goes back to a direct connection. */
    fun clearProxy(onResult: (String?) -> Unit) {
        scope.launch {
            settings.clearProxy()
            val failure = runCatching {
                client.applyProxy(null)
                client.reconnect()
            }.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(failure) }
        }
    }

    /**
     * Reads a `tg://proxy?...`, `t.me/proxy?...`, `tg://socks?...` or `t.me/socks?...` link.
     *
     * Parsed here rather than in Swift so the two clients accept exactly the same links: the JVM
     * build reuses this same [ProxyLink] parser, and a second implementation would drift the moment
     * Telegram adds a parameter.
     *
     * Returns the entered values only - nothing is saved. Filling the form and saving it are
     * separate steps because a link may point at a host the user wants to edit before dialling.
     */
    fun parseProxyLink(link: String): ProxyPayload? =
        ProxyLink.parse(link)?.let { ProxyPayload.from(it, enabled = true) }

    /**
     * Hands the saved route to TDLib and forces a fresh dial.
     *
     * [TdJsonTelegramClient.reconnect] is the drop-network-and-restore dance TDLib needs; a proxy
     * change does not take effect on its own while sockets are already open. Failure is reported
     * rather than thrown because the route is already saved: the user can keep the entry even when
     * the network is down, and retrying later is the normal path, not an error state.
     */
    private suspend fun applyProxyAndReport(): String? = runCatching {
        client.applyProxy(savedProxyForDial())
        client.reconnect()
        null
    }.getOrElse { it.message ?: it::class.simpleName }

    /** The route to dial: null unless it is both configured and switched on. */
    private fun savedProxyForDial(): TelegramProxy? {
        // The profile list wins. The single route below is only reached on an install that has not
        // migrated yet, and reading it through `activeProxy()` is what performs that migration.
        settings.activeProxy()?.toProxy()?.let { return it }
        val stored = settings.proxy() ?: return null
        if (!stored.enabled) return null
        return stored.toProxy()
    }

    /**
     * Restores the saved route on launch.
     *
     * Done before the first network attempt so a user behind a firewall is not made to wait out a
     * direct-connection failure and then sign in again; the route is already on disk and needs no
     * interaction to apply.
     */
    private suspend fun applyStoredProxyOnLaunch() {
        val target = savedProxyForDial() ?: return
        runCatching { client.applyProxy(target) }
            .onFailure { SafeLog.w(TAG, "could not apply the saved proxy", it) }
    }

    // ---- proxy profiles ----------------------------------------------------------------------

    /**
     * The last test result per profile id.
     *
     * Held for this session only. A latency written to disk would be a claim about a network that
     * has since changed, and a stale "已通过" badge on a route that no longer works is worse than no
     * badge at all. Replaced wholesale rather than mutated so a read on another thread sees either
     * the old map or the new one, never a half-written one.
     */
    @kotlin.concurrent.Volatile
    private var proxyTests: Map<String, ProxyTestOutcome> = emptyMap()

    /**
     * Last measured download rate per route id, in bytes per second.
     *
     * Kept beside the ping result rather than inside it: the ping never moves the connection,
     * while the rate is measured by dialling the route for a few seconds. Both are cleared when
     * the route is edited or deleted, because neither was taken through the new address.
     */
    @kotlin.concurrent.Volatile
    private var proxySpeeds: Map<String, Long> = emptyMap()

    private var proxyIdCounter: Int = 0

    /** Every saved route, with this session's test result attached. */
    fun proxyProfiles(): List<ProxyProfileSnapshot> {
        // Read the list first: on an install that predates it, that call is what performs the
        // migration and decides which route ends up active.
        val profiles = settings.proxyProfiles()
        val activeId = settings.activeProxyId()
        val tests = proxyTests
        val speeds = proxySpeeds
        return profiles.map { profile ->
            val outcome = tests[profile.id]
            ProxyProfileSnapshot(
                id = profile.id,
                label = profile.displayLabel,
                type = profile.type,
                host = profile.host,
                port = profile.port,
                username = profile.username,
                hasPassword = profile.password.isNotBlank(),
                hasSecret = profile.secret.isNotBlank(),
                active = profile.id == activeId,
                latencyMillis = outcome?.latencyMillis ?: 0L,
                error = outcome?.error,
                tested = outcome != null,
                bytesPerSecond = speeds[profile.id] ?: 0L,
            )
        }
    }

    /**
     * Creates or updates one route.
     *
     * [id] null means "add"; anything else edits that row in place, which is what keeps the name,
     * the id and any test result tied together across an edit. [password] and [secret] follow the
     * three-state rule the single-route form used - null keeps, "" clears, a value replaces - so
     * editing only the port cannot silently wipe a credential the field never showed.
     *
     * Editing the active route applies it at once: a saved address the app is not dialling is the
     * confusing state, not the safe one.
     */
    fun saveProxyProfile(
        id: String?,
        label: String,
        type: String,
        host: String,
        port: Int,
        username: String,
        password: String?,
        secret: String?,
        onResult: (String?) -> Unit
    ) {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) {
            deliver { onResult("请填写代理服务器地址。") }
            return
        }
        if (port !in 1..65535) {
            deliver { onResult("端口需要在 1 到 65535 之间。") }
            return
        }
        val profiles = settings.proxyProfiles()
        val existing = id?.takeIf { it.isNotEmpty() }?.let { wanted -> profiles.firstOrNull { it.id == wanted } }
        val profile = ProxyProfilePayload(
            id = existing?.id ?: newProxyId(),
            label = label.trim(),
            type = type,
            host = trimmedHost,
            port = port,
            username = username.trim(),
            // null keeps whatever was stored, even when the address changed: an edited host with a
            // wiped password fails auth and says so, while a silently cleared one looks like the
            // server rejecting a credential the user never touched.
            password = password ?: existing?.password.orEmpty(),
            secret = secret ?: existing?.secret.orEmpty(),
        )
        if (profile.toProxy() == null) {
            deliver { onResult("这个代理类型 TeleDrive 无法使用。") }
            return
        }
        val next = if (existing == null) {
            profiles + profile
        } else {
            profiles.map { if (it.id == existing.id) profile else it }
        }
        scope.launch {
            settings.setProxyProfiles(next)
            // A changed route invalidates the old measurement: it was taken through different bytes.
            proxyTests = proxyTests - profile.id
            proxySpeeds = proxySpeeds - profile.id
            val failure = if (settings.activeProxyId() == profile.id) applyProxyAndReport() else null
            deliver { onResult(failure) }
        }
    }

    /** Forgets one route. Deleting the active one falls back to a direct connection. */
    fun deleteProxyProfile(id: String, onResult: (String?) -> Unit) {
        scope.launch {
            settings.setProxyProfiles(settings.proxyProfiles().filterNot { it.id == id })
            proxyTests = proxyTests - id
            proxySpeeds = proxySpeeds - id
            val wasActive = settings.activeProxyId() == id
            if (wasActive) settings.setActiveProxyId("")
            val failure = if (wasActive) applyProxyAndReport() else null
            deliver { onResult(failure) }
        }
    }

    /**
     * Turns one route on, or every route off when [id] is null.
     *
     * Switching is one action on purpose: saving and enabling separately is what leaves the app
     * looking configured while dialling directly - the state that is hardest to diagnose from the
     * outside. Reconnecting immediately is the other half; TDLib keeps existing sockets open, so a
     * new route does not take effect until the old connection is dropped.
     */
    fun activateProxyProfile(id: String?, onResult: (String?) -> Unit) {
        scope.launch {
            val wanted = id?.takeIf { it.isNotEmpty() }
            if (wanted != null) {
                val profile = settings.proxyProfiles().firstOrNull { it.id == wanted }
                if (profile == null || !profile.isConfigured) {
                    deliver { onResult("这个代理还没填完整。") }
                    return@launch
                }
            }
            settings.setActiveProxyId(wanted.orEmpty())
            val failure = applyProxyAndReport()
            deliver { onResult(failure) }
        }
    }

    /**
     * Tests one route: the ping first, then what a download actually moves through it.
     *
     * The ping does not switch the active route - measuring a candidate and dialling through it
     * are separate decisions, and a test that silently reconnected would drop whatever was
     * uploading. The rate cannot be had that way: TDLib only carries data over the one route it
     * dials, so the rate test briefly switches to the candidate and switches back in a `finally`.
     * When it cannot run (no file to sample, no connection within the wait) the ping result is
     * still recorded and the row simply shows a latency.
     */
    fun testProxyProfile(id: String, onResult: (String?) -> Unit) {
        scope.launch {
            val profile = settings.proxyProfiles().firstOrNull { it.id == id }
            val proxy = profile?.toProxy()
            if (profile == null || proxy == null) {
                deliver { onResult("这个代理还没填完整。") }
                return@launch
            }
            val outcome = client.measureProxy(proxy)
            proxyTests = proxyTests + (id to outcome)
            if (!outcome.isSuccess) {
                deliver { onResult(outcome.error) }
                return@launch
            }
            measureSpeedThrough(profile)?.let { speed ->
                proxySpeeds = proxySpeeds + (id to speed)
            }
            deliver { onResult(null) }
        }
    }

    /**
     * Samples a real drive file through [profile] and returns its rate in bytes per second.
     *
     * The route is switched for the duration of the sample and the previously active route is
     * restored in a `finally`, so an early return or a failed download never leaves the user on a
     * route they did not pick. The sample stops at [SPEED_TEST_SAMPLE_MILLIS]; the file is chosen
     * among files this device has not downloaded yet, because a cached file would report a rate
     * that says nothing about the route.
     */
    private suspend fun measureSpeedThrough(profile: ProxyProfilePayload): Long? {
        val candidates = _files.value.values.flatten()
            .filter { it.remoteFileId.isNotBlank() && it.sizeBytes > 0L && it.remoteFileId !in _downloads.value }
        val file = candidates
            .filter { it.sizeBytes in SPEED_TEST_MIN_BYTES..SPEED_TEST_MAX_BYTES }
            .maxByOrNull { it.sizeBytes }
            ?: candidates.maxByOrNull { it.sizeBytes }
            ?: return null
        val previous = settings.activeProxyId()
        var speed: Long? = null
        try {
            settings.setActiveProxyId(profile.id)
            if (applyProxyAndReport() != null) return null
            val ready = withTimeoutOrNull(SPEED_TEST_CONNECT_MILLIS) {
                client.connectionState.first { it == TelegramConnectionState.READY }
            }
            if (ready != null) {
                val started = TimeSource.Monotonic.markNow()
                var bytes = 0L
                try {
                    withTimeoutOrNull(SPEED_TEST_SAMPLE_MILLIS) {
                        client.downloadDocument(file.remoteFileId).collect { event ->
                            when (event) {
                                is TelegramDownloadEvent.Progress -> bytes = maxOf(bytes, event.transferredBytes)
                                is TelegramDownloadEvent.Completed -> bytes = maxOf(bytes, event.sizeBytes)
                            }
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    SafeLog.w(TAG, "the speed test download failed", failure)
                }
                val elapsed = started.elapsedNow().inWholeMilliseconds
                if (bytes > 0L && elapsed > 0L) speed = bytes * 1000L / elapsed
                // The sample normally ends by timing out; tell TDLib to stop pulling bytes too.
                runCatching { client.cancelDownload(file.remoteFileId) }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            SafeLog.w(TAG, "the speed test could not run", failure)
        } finally {
            runCatching {
                settings.setActiveProxyId(previous)
                applyProxyAndReport()
            }.onFailure { SafeLog.w(TAG, "could not restore the active proxy after a speed test", it) }
        }
        return speed
    }

    /** Ids only need to be unique on this device; the random tail keeps two quick adds apart. */
    private fun newProxyId(): String {
        proxyIdCounter += 1
        return "p" + proxyIdCounter + "-" + kotlin.random.Random.nextLong(0L, Long.MAX_VALUE).toString(36)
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
            // Bookkeeping messages share the channel with the user's files: the folder index, the
            // key backup and the drive index are all uploaded here. They are not files and must
            // never become rows, or the drive would show a passphrase blob as if it were something
            // to open.
            val documents = fetched?.documents.orEmpty().filterNot { isInternalDocument(it) }
            val nextFrom = fetched?.nextFromMessageId ?: 0L
            // Everything this launch has seen, so reaching the end can become an index. The raw
            // page goes in, index messages included: the accumulator splits them out itself, and
            // without that the index message would have to be found again by pointer only.
            if (fetched != null) index.note(chatId, fetched.documents)
            val page = fetched?.let {
                FilePageSnapshot(documents.map { document -> snapshotOf(document) }, nextFrom)
            }
            if (page != null && fetched != null) {
                // A page that held nothing but bookkeeping messages says nothing at all about the
                // files: the drive may be full, with the backup posted last. Writing it to the
                // cache would record a newest id of zero, and the next launch would compare that
                // against a real page and treat an untouched drive as emptied. So the cursor is
                // passed on and the cache is left alone.
                if (documents.isEmpty() && fetched.documents.isNotEmpty()) {
                    val kept = _files.value[chatId].orEmpty()
                    if (kept.isNotEmpty()) publishFiles(chatId, kept)
                    deliver { onResult(FilePageSnapshot(kept, nextFrom), null) }
                    return@launch
                }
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
                    // Nothing cached on this device. The drive may still carry an index written by
                    // this build or by Android, which turns the whole channel into one download
                    // instead of a page per screenful. Only when there is no cache: an index is a
                    // listing taken at some moment, and preferring it over a newer local cache
                    // would bring back files the user has since deleted.
                    if (cached == null) {
                        val restored = runCatching { index.load(chatId) }
                            .getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                        if (restored != null) {
                            cache.storePage(
                                chatId,
                                IosDriveCache.CachedPage(
                                    chatId = chatId,
                                    newestMessageId = restored.maxOf { it.messageId },
                                    oldestMessageId = restored.minOf { it.messageId },
                                    // Marked incomplete on purpose: the cursor still comes from the
                                    // network page below, and a later scroll must be able to ask
                                    // the channel for what the index might have missed.
                                    complete = false,
                                    cachedAtSeconds = currentTimeSeconds(),
                                    files = restored.map {
                                        it.toCached(
                                            isSealedCaption(it.caption),
                                            manifestOf(it.caption)?.folderPath.orEmpty(),
                                        )
                                    },
                                ),
                            )
                            val rows = restored.map { document -> snapshotOf(document) }
                            publishFiles(chatId, rows)
                            deliver { onResult(FilePageSnapshot(rows, 0L), null) }
                            return@launch
                        }
                    }
                    cache.storePage(
                        chatId,
                        IosDriveCache.CachedPage(
                            chatId = chatId,
                            newestMessageId = newest,
                            oldestMessageId = page.files.minOfOrNull { it.messageId } ?: 0L,
                            complete = page.nextFromMessageId == 0L,
                            cachedAtSeconds = currentTimeSeconds(),
                            files = documents.map { it.toCached(isSealedCaption(it.caption), manifestOf(it.caption)?.folderPath.orEmpty()) },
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
                // The cursor ran out, so this launch has now seen the whole channel and the pages
                // it gathered are worth writing down as an index. Launched separately because it
                // uploads: the list must not wait for a bookkeeping file to appear.
                if (nextFrom == 0L) {
                    scope.launch {
                        runCatching { index.refreshIfComplete(chatId) }
                            .onFailure { SafeLog.w(TAG, "index refresh failed", it) }
                    }
                }
            }
            val message = result.exceptionOrNull()?.message
            deliver { onResult(page, message) }
        }
    }

    /**
     * The groups to show above a drive's files, derived from what is already in the channel.
     *
     * Every manifest the JVM build writes carries `folderPath`, so this needs no index of its own:
     * the answer is rebuilt from the rows the list already has. Intermediate paths are included -
     * "Photos" appears because "Photos/2024" exists - so the shell can draw a tree without guessing
     * which levels are real. A path that only exists because the user created it here comes from
     * [IosFileGroups] and is marked [GroupSnapshot.pinned].
     *
     * Always synchronous and always succeeds: this reads memory and one small local file, and a
     * list that cannot show its groups should still show its files.
     */
    fun groups(chatId: Long): List<GroupSnapshot> {
        // Trashed files keep their folder path but must not be counted: a group whose every file is
        // in the trash would otherwise show a size and then open on an empty list.
        val files = _files.value[chatId].orEmpty().filter { it.trashedAt == null }
        // Direct membership only: a file in "Photos/2024" counts for "Photos/2024", not for its
        // parent, or a parent's badge would read as the total of everything beneath it.
        val direct = files.map { it.folderPath }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        // Rolled up from the direct counts, one level at a time: "how many files are under
        // Photos" cannot be answered by the direct map alone, and answering it from the file list
        // again for every row would walk the whole drive once per group.
        val totals = HashMap<String, Int>()
        direct.forEach { (path, count) ->
            var cursor = path
            while (cursor.isNotEmpty()) {
                totals[cursor] = (totals[cursor] ?: 0) + count
                cursor = cursor.substringBeforeLast('/', missingDelimiterValue = "")
            }
        }
        val implied = LinkedHashSet<String>()
        direct.keys.forEach { path ->
            var prefix = path.substringBeforeLast('/', missingDelimiterValue = "")
            while (prefix.isNotEmpty()) {
                implied += prefix
                prefix = prefix.substringBeforeLast('/', missingDelimiterValue = "")
            }
        }
        val pinned = fileGroups.groups(chatId)
        val pinnedPaths = pinned.map { it.path }.toSet()
        // Shallowest first, so the tree reads top-down; ties are alphabetical so the order is
        // stable between refreshes instead of following map iteration.
        val allPaths = (direct.keys + implied + pinnedPaths)
            .sortedWith(compareBy<String> { it.count { c -> c == '/' } }.thenBy { it.lowercase() })
        return allPaths.map { path ->
            val name = fileGroups.displayNameOf(chatId, path)
            GroupSnapshot(
                chatId = chatId,
                path = path,
                displayName = name,
                depth = path.count { c -> c == '/' },
                directFileCount = direct[path] ?: 0,
                totalFileCount = totals[path] ?: 0,
                pinned = path in pinnedPaths,
            )
        }
    }

    // ------------------------------------------------------------ folders, trash and the gallery
    //
    // The desktop build browses one folder at a time: enter a folder, see its subfolders and then its
    // files, walk back up through a breadcrumb. The earlier version of this facade returned every
    // path in one flat list and let the shell rebuild a tree from `depth`, which interleaved
    // unrelated branches and hung children under the wrong parent - the "the grouping is a mess"
    // report. The functions below are that one-level-at-a-time model, built on the paths the
    // manifests already carry, so nothing has to be migrated to use them.

    /**
     * One folder's contents: its subfolders, then its files, plus the breadcrumb back to the root.
     *
     * [sort] is "name", "date", "size" or "kind", matching the desktop sort menu; [ascending] is the
     * direction of that field. Folders and files are ordered separately, as they are there, so the
     * direction never shuffles folders into the middle of the file list.
     *
     * Synchronous like [groups]: this reads the rows already in memory plus one small local file.
     */
    /**
     * Every folder in the drive, as full paths, in picker order.
     *
     * Built from the index rather than by walking [folderListing] level by level: a move has to
     * offer folders that hold nothing yet, and those exist only in the index.
     */
    fun folderPaths(chatId: Long): List<String> {
        val fromIndex = fileGroups.groups(chatId).map { normaliseFolder(it.path) }
        val fromFiles = _files.value[chatId].orEmpty()
            .filter { it.trashedAt == null }
            .map { normaliseFolder(it.folderPath) }
        return (fromIndex + fromFiles)
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
    }

    fun folderListing(
        chatId: Long,
        path: String,
        sort: String,
        ascending: Boolean,
    ): FolderListingSnapshot {
        val here = normaliseFolder(path)
        val rows = _files.value[chatId].orEmpty().filter { it.trashedAt == null }
        // Direct membership only, so a parent's badge is not the total of everything beneath it.
        val direct = HashMap<String, Int>()
        rows.forEach { file ->
            val folder = normaliseFolder(file.folderPath)
            if (folder.isEmpty()) return@forEach
            direct[folder] = (direct[folder] ?: 0) + 1
        }
        // Rolled up one level at a time: "how many files are under Photos" cannot come from the
        // direct map, and recomputing it per row would walk the whole drive for every folder.
        val totals = HashMap<String, Int>()
        direct.forEach { (folder, count) ->
            var cursor = folder
            while (cursor.isNotEmpty()) {
                totals[cursor] = (totals[cursor] ?: 0) + count
                cursor = parentFolderOf(cursor)
            }
        }
        val pinned = fileGroups.groups(chatId).map { normaliseFolder(it.path) }
        val known = LinkedHashSet<String>()
        (direct.keys + pinned).forEach { folder ->
            if (folder.isEmpty()) return@forEach
            var cursor = folder
            while (cursor.isNotEmpty()) {
                known += cursor
                cursor = parentFolderOf(cursor)
            }
        }
        val pinnedPaths = pinned.toSet()
        val folders = known
            .filter { parentFolderOf(it) == here }
            .map { child ->
                FolderSnapshot(
                    chatId = chatId,
                    path = child,
                    name = fileGroups.displayNameOf(chatId, child).ifEmpty { leafNameOf(child) },
                    directFileCount = direct[child] ?: 0,
                    totalFileCount = totals[child] ?: 0,
                    subfolderCount = known.count { parentFolderOf(it) == child },
                    pinned = child in pinnedPaths,
                )
            }
            .sortedWith(compareBy<FolderSnapshot> { it.name.lowercase() }.thenBy { it.name })
        val files = sortFiles(rows.filter { normaliseFolder(it.folderPath) == here }, sort, ascending)
        return FolderListingSnapshot(
            chatId = chatId,
            path = here,
            crumbs = crumbsFor(here),
            folders = if (ascending) folders else folders.reversed(),
            files = files,
            totalFileCount = totals[here] ?: files.size,
        )
    }

    /**
     * What the trash holds for this drive, newest first.
     *
     * Trashed rows stay in the facade's list and are hidden from [IosAppObserver.onFilesChanged], so
     * this is a filter over what is already in memory rather than a second query.
     */
    fun trashEntries(chatId: Long): List<TrashEntrySnapshot> = _files.value[chatId].orEmpty()
        .filter { it.trashedAt != null }
        .sortedByDescending { it.trashedAt ?: 0L }
        .map { row ->
            TrashEntrySnapshot(
                chatId = chatId,
                messageId = row.messageId,
                remoteFileId = row.remoteFileId,
                fileName = row.fileName,
                mimeType = row.mimeType,
                sizeBytes = row.sizeBytes,
                folderPath = row.folderPath,
                trashedAt = row.trashedAt ?: 0L,
                encrypted = row.encrypted,
                locked = row.locked,
            )
        }

    fun moveToTrash(chatId: Long, messageIds: List<Long>, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val rows = _files.value[chatId].orEmpty()
                val targets = messageIds.mapNotNull { id -> rows.firstOrNull { it.messageId == id } }
                require(targets.isNotEmpty()) { "nothing to move to the trash" }
                stampTrash(chatId, targets)
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Trashes everything under one folder, as the desktop build does.
     *
     * A folder here has no row of its own - it exists because files name it - so trashing it means
     * trashing its files, and the folder disappears when it has none left. The pin is dropped too:
     * otherwise a folder the user created would sit in the list empty and unopenable.
     */
    fun trashFolder(chatId: Long, path: String, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val folder = normaliseFolder(path)
                require(folder.isNotEmpty()) { "the drive root cannot be trashed" }
                val targets = _files.value[chatId].orEmpty().filter { row ->
                    if (row.trashedAt != null) return@filter false
                    val rowPath = normaliseFolder(row.folderPath)
                    rowPath == folder || rowPath.startsWith("$folder/")
                }
                // An empty folder is still a folder: it can be trashed and restored as long as the
                // local index remembers it, so this no longer refuses to act without files.
                val stamp = stampTrash(chatId, targets)
                fileGroups.trash(chatId, folder, stamp)
                // Pinned folders beneath it go too, so restoring the parent brings the tree back
                // instead of leaving orphaned empty folders behind.
                fileGroups.groups(chatId)
                    .map { normaliseFolder(it.path) }
                    .filter { it.startsWith("$folder/") }
                    .forEach { descendant -> fileGroups.trash(chatId, descendant, stamp) }
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * The folders in the trash, newest first, with what they still hold.
     *
     * A folder is only a path here, so the count is of the trashed rows whose folder is this one or
     * beneath it: that is what "restore this folder" will actually bring back, and the trash screen
     * needs the number before the restore to say so.
     */
    fun trashFolders(chatId: Long): List<TrashedFolderSnapshot> {
        val trashedRows = _files.value[chatId].orEmpty().filter { it.trashedAt != null }
        return fileGroups.trashedGroups(chatId).map { group ->
            val prefix = normaliseFolder(group.path)
            val inside = trashedRows.filter { row ->
                val rowPath = normaliseFolder(row.folderPath)
                rowPath == prefix || rowPath.startsWith("$prefix/")
            }
            TrashedFolderSnapshot(
                chatId = chatId,
                path = prefix,
                name = group.displayName.ifEmpty { leafNameOf(prefix) },
                trashedAt = group.trashedAt ?: 0L,
                fileCount = inside.size,
                sizeBytes = inside.sumOf { it.sizeBytes },
            )
        }
    }

    /**
     * Brings a folder and everything under it back.
     *
     * One caption edit per file, then one publish: restoring a folder of forty files is forty
     * edits and the list should change once, not forty times.
     */
    fun restoreFolder(chatId: Long, path: String, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val folder = normaliseFolder(path)
                require(folder.isNotEmpty()) { "the drive root has no row of its own" }
                val rows = _files.value[chatId].orEmpty()
                val targets = rows.filter { row ->
                    row.trashedAt != null && normaliseFolder(row.folderPath).let { rowPath ->
                        rowPath == folder || rowPath.startsWith("$folder/")
                    }
                }
                rewriteTrash(chatId, targets, null)
                trashIndex.restore(targets.map { it.messageId })
                fileGroups.restore(chatId, folder)
                fileGroups.trashedGroups(chatId)
                    .map { normaliseFolder(it.path) }
                    .filter { it.startsWith("$folder/") }
                    .forEach { descendant -> fileGroups.restore(chatId, descendant) }
                val ids = targets.map { it.messageId }.toSet()
                publishFiles(
                    chatId,
                    rows.map { row -> if (row.messageId in ids) row.copy(trashedAt = null) else row },
                )
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /** Deletes a trashed folder for good, with everything that was trashed inside it. */
    fun deleteFolderForever(chatId: Long, path: String, onResult: (String?) -> Unit) {
        val folder = normaliseFolder(path)
        val ids = _files.value[chatId].orEmpty()
            .filter { row ->
                row.trashedAt != null && normaliseFolder(row.folderPath).let { rowPath ->
                    rowPath == folder || rowPath.startsWith("$folder/")
                }
            }
            .map { it.messageId }
        if (ids.isEmpty()) {
            // Only the index knows this folder; drop it and answer, rather than reporting a
            // failure for an empty folder that the user can see is empty.
            fileGroups.unpin(chatId, folder)
            deliver { onResult(null) }
            return
        }
        deleteFromTrash(chatId, ids, onResult)
        fileGroups.unpin(chatId, folder)
    }

    fun restoreFromTrash(chatId: Long, messageIds: List<Long>, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                val rows = _files.value[chatId].orEmpty()
                val targets = messageIds.mapNotNull { id -> rows.firstOrNull { it.messageId == id } }
                require(targets.isNotEmpty()) { "nothing to restore" }
                rewriteTrash(chatId, targets, null)
                trashIndex.restore(messageIds)
                val ids = messageIds.toSet()
                publishFiles(chatId, rows.map { row -> if (row.messageId in ids) row.copy(trashedAt = null) else row })
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Deletes for good, then removes every trace on this device.
     *
     * The order matters: the messages go first, so a failure there leaves the rows in place and the
     * user can retry, instead of a row vanishing from the trash while the file is still in the
     * channel. The local copy goes with it - a deleted file should not keep occupying the device.
     */
    fun deleteFromTrash(chatId: Long, messageIds: List<Long>, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching {
                require(messageIds.isNotEmpty()) { "nothing to delete" }
                client.deleteMessages(chatId, messageIds)
                forgetDeleted(chatId, messageIds)
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    fun emptyTrash(chatId: Long, onResult: (String?) -> Unit) {
        val trashed = _files.value[chatId].orEmpty().filter { it.trashedAt != null }
        val folders = fileGroups.trashedGroups(chatId)
        if (trashed.isEmpty() && folders.isEmpty()) {
            deliver { onResult(null) }
            return
        }
        // An empty folder has no message to delete, so it only ever exists in the index; without
        // this the screen would empty and the folders would come straight back on the next pass.
        folders.forEach { fileGroups.unpin(chatId, it.path) }
        if (trashed.isEmpty()) {
            deliver { onResult(null) }
            return
        }
        deleteFromTrash(chatId, trashed.map { it.messageId }, onResult)
    }

    /**
     * Deletes what has been in the trash longer than [retentionDays].
     *
     * Called on entering the trash rather than on a timer: iOS gives no background execution here,
     * and a sweep the user never watches is indistinguishable from one that did not run.
     */
    fun clearExpiredTrash(chatId: Long, retentionDays: Int, onResult: (String?) -> Unit) {
        if (retentionDays <= 0) {
            deliver { onResult(null) }
            return
        }
        val cutoff = currentTimeSeconds() - retentionDays.toLong() * 86_400L
        val ids = _files.value[chatId].orEmpty()
            .filter { row -> row.trashedAt?.let { it < cutoff } == true }
            .map { it.messageId }
        if (ids.isEmpty()) {
            deliver { onResult(null) }
            return
        }
        deleteFromTrash(chatId, ids, onResult)
    }

    /**
     * Media for the gallery, newest first.
     *
     * [tab] is "all", "photos" or "videos" - the desktop tabs minus "albums", which there means the
     * device's own photo library and has no counterpart here. Days are not grouped in Kotlin on
     * purpose: the shell already has a calendar with the user's time zone, and grouping by a UTC
     * midnight would put late-night photos on the wrong day.
     */
    fun galleryFiles(chatId: Long, tab: String): List<FileSnapshot> =
        _files.value[chatId].orEmpty()
            .filter { it.trashedAt == null }
            .filter { file ->
                val mime = file.mimeType.lowercase()
                when (tab.lowercase()) {
                    "photos" -> mime.startsWith("image/")
                    "videos" -> mime.startsWith("video/")
                    else -> mime.startsWith("image/") || mime.startsWith("video/")
                }
            }
            .sortedByDescending { it.dateSeconds }

    /**
     * Stamps the rows as trashed: caption first where a manifest exists, local index always.
     *
     * The caption is what makes the trash visible to the Android and desktop builds, so it is
     * rewritten whenever there is a manifest to rewrite. A file uploaded by a build that predates
     * manifests has none - overwriting its caption would throw away whatever note it carries - so
     * only the local index learns about that one, and it is trashed on this device alone. That limit
     * is real, and preferable to destroying a caption to hide it.
     */
    private suspend fun stampTrash(chatId: Long, targets: List<FileSnapshot>): Long {
        val stamp = currentTimeSeconds()
        rewriteTrash(chatId, targets, stamp)
        trashIndex.move(
            targets.map { row ->
                TrashRecord(
                    messageId = row.messageId,
                    remoteFileId = row.remoteFileId,
                    trashedAt = stamp,
                    folderPath = row.folderPath,
                    fileName = row.fileName,
                )
            },
        )
        val ids = targets.map { it.messageId }.toSet()
        publishFiles(
            chatId,
            _files.value[chatId].orEmpty().map { row ->
                if (row.messageId in ids) row.copy(trashedAt = stamp) else row
            },
        )
        return stamp
    }

    private suspend fun rewriteTrash(chatId: Long, targets: List<FileSnapshot>, stamp: Long?) {
        val captions = HashMap<Long, String>()
        targets.forEach { row ->
            val manifest = manifestOf(row.caption) ?: return@forEach
            val sealed = isSealedCaption(row.caption)
            val caption = manifestCodec.encode(manifest.copy(trashedAt = stamp), sealed)
            client.editCaption(chatId, row.messageId, caption)
            captions[row.messageId] = caption
        }
        // The rows keep the caption the channel now carries. Without this the manifest read back on
        // the next edit would be the pre-trash one, and a rename after a restore would silently
        // re-apply the old trash stamp.
        if (captions.isNotEmpty()) {
            _files.value[chatId]?.let { rows ->
                publishFiles(
                    chatId,
                    rows.map { row -> captions[row.messageId]?.let { row.copy(caption = it) } ?: row },
                )
            }
        }
    }

    private suspend fun forgetDeleted(chatId: Long, messageIds: List<Long>) {
        val ids = messageIds.toSet()
        val rows = _files.value[chatId].orEmpty()
        rows.filter { it.messageId in ids }.forEach { row ->
            val record = downloads.record(row.remoteFileId)
            if (record != null) {
                savedCopyPaths(record).forEach { path -> runCatching { removeFile(path) } }
                downloads.forget(listOf(row.remoteFileId))
            }
        }
        cache.forgetFiles(chatId, ids)
        trashIndex.forget(messageIds)
        publishFiles(chatId, rows.filterNot { it.messageId in ids })
    }

    private fun sortFiles(files: List<FileSnapshot>, sort: String, ascending: Boolean): List<FileSnapshot> {
        val base = when (sort) {
            "date" -> files.sortedBy { it.dateSeconds }
            "size" -> files.sortedBy { it.sizeBytes }
            "kind" -> files.sortedWith(
                compareBy<FileSnapshot> { kindRankOf(it.mimeType) }.thenBy { it.fileName.lowercase() },
            )
            else -> files.sortedWith(
                compareBy<FileSnapshot> { it.fileName.lowercase() }.thenBy { it.fileName },
            )
        }
        return if (ascending) base else base.reversed()
    }

    /**
     * The breadcrumb for a path, root first.
     *
     * The root's label is left empty on purpose: the shell owns the localization of "All files", and
     * a translated string baked into Kotlin would be the only one it could not change.
     */
    private fun crumbsFor(path: String): List<CrumbSnapshot> {
        val crumbs = mutableListOf(CrumbSnapshot(path = "", name = ""))
        if (path.isEmpty()) return crumbs
        var cursor = ""
        path.split('/').forEach { segment ->
            cursor = if (cursor.isEmpty()) segment else "$cursor/$segment"
            crumbs += CrumbSnapshot(path = cursor, name = segment)
        }
        return crumbs
    }

    private fun normaliseFolder(path: String): String =
        path.split('/').filter { it.isNotBlank() }.joinToString("/")

    private fun parentFolderOf(path: String): String =
        path.substringBeforeLast('/', missingDelimiterValue = "")

    private fun leafNameOf(path: String): String = path.substringAfterLast('/')

    private fun kindRankOf(mimeType: String): Int {
        val mime = mimeType.lowercase()
        return when {
            mime.startsWith("image/") -> 0
            mime.startsWith("video/") -> 1
            mime.startsWith("audio/") -> 2
            mime == "application/pdf" || mime.startsWith("text/") -> 3
            mime.contains("zip") || mime.contains("archive") || mime.contains("compressed") -> 4
            else -> 5
        }
    }

    /**
     * Reads a drive from top to bottom and keeps the result.
     *
     * Opening a drive costs one search and returns one screenful, so the list has only ever shown
     * what that page held: on a drive of thousands the folder badges count the first hundred, the
     * groups that only occur further down are missing, and every new upload pushes older files out
     * of view. This walks the channel until the cursor runs out, publishes progress as it goes,
     * then writes the drive index so the next launch reads the whole listing in one request
     * instead of walking again.
     *
     * [onResult] fires once, at the end. Progress is polled through [currentIndexScan] rather than
     * pushed: it changes every page, and every push would cross the Kotlin/Swift boundary to
     * redraw a number the list can read on its own next tick.
     */
    fun indexDrive(chatId: Long, onResult: (String?) -> Unit) {
        indexDrive(chatId, false, onResult)
    }

    /**
     * A scan the user asked for, which walks the channel even when the cache looks complete.
     *
     * The complete-cache shortcut below is right for the automatic path - it is what stops every
     * visit from re-reading thousands of messages - but it is wrong for a manual refresh, where the
     * whole point is to distrust what is on disk.
     */
    fun rescanDrive(chatId: Long, onResult: (String?) -> Unit) {
        indexDrive(chatId, true, onResult)
    }

    fun indexDrive(chatId: Long, force: Boolean, onResult: (String?) -> Unit) {
        if (_indexScans.value[chatId]?.running == true) {
            deliver { onResult(null) }
            return
        }
        // Opening a drive that is already fully cached must not cost a walk. The listing on disk is
        // the whole channel as of the last scan; new files arrive through the live message updates
        // wired in [watchDrive], and a user who suspects otherwise has [rescanDrive].
        if (!force) {
            val cached = cache.loadPage(chatId)
            if (cached != null && cached.complete) {
                SafeLog.d(TAG, "index $chatId: cache complete (${cached.files.size} files), skipping scan")
                deliver { onResult(null) }
                return
            }
        }
        publishScan(IndexScanSnapshot(chatId = chatId, scanned = 0, done = false, running = true))
        scope.launch {
            var scanned = 0
            val result = runCatching {
                var from = 0L
                var pages = 0
                val documents = mutableListOf<RemoteDocument>()
                val known = mutableSetOf<Long>()
                while (true) {
                    val fetched = client.fetchDocuments(chatId, from, SCAN_PAGE_SIZE)
                    pages++
                    // The raw page, index messages included: the accumulator strips them, and
                    // without it the end of this walk could not refresh the index.
                    index.note(chatId, fetched.documents)
                    fetched.documents.forEach { document ->
                        if (!isInternalDocument(document) && known.add(document.messageId)) {
                            documents += document
                        }
                    }
                    scanned = documents.size
                    publishScan(IndexScanSnapshot(chatId, scanned, done = false, running = true))
                    if (fetched.nextFromMessageId == 0L) break
                    // A drive that keeps growing while it is walked would never end; the cap is
                    // high enough for any real drive and still bounds the requests spent on one.
                    if (pages >= MAX_SCAN_PAGES) break
                    from = fetched.nextFromMessageId
                }
                val rows = documents.map { document -> snapshotOf(document) }
                    .sortedByDescending { it.messageId }
                publishFiles(chatId, rows)
                // Written as one complete page: this is the first time this device has held the
                // whole listing, and a cache that still said "incomplete" would send the next
                // launch back to paging one screenful at a time.
                runCatching {
                    cache.storePage(
                        chatId,
                        IosDriveCache.CachedPage(
                            chatId = chatId,
                            newestMessageId = rows.maxOfOrNull { it.messageId } ?: 0L,
                            oldestMessageId = rows.minOfOrNull { it.messageId } ?: 0L,
                            complete = true,
                            cachedAtSeconds = currentTimeSeconds(),
                            files = documents.map { document ->
                                document.toCached(
                                    isSealedCaption(document.caption),
                                    manifestOf(document.caption)?.folderPath.orEmpty(),
                                )
                            },
                        ),
                    )
                }.onFailure { SafeLog.w(TAG, "could not cache the full index", it) }
                // An upload, so it must not hold the list up: the rows are already published.
                scope.launch {
                    runCatching { index.refreshIfComplete(chatId) }
                        .onFailure { SafeLog.w(TAG, "index refresh failed", it) }
                }
            }
            val failure = result.exceptionOrNull()
            publishScan(
                IndexScanSnapshot(
                    chatId = chatId,
                    scanned = scanned,
                    done = failure == null,
                    running = false,
                    error = failure?.message ?: failure?.let { it::class.simpleName },
                ),
            )
            deliver { onResult(failure?.message ?: failure?.let { it::class.simpleName }) }
        }
    }

    /** How far the scan of [chatId] has got, or null when it has never run. */
    fun currentIndexScan(chatId: Long): IndexScanSnapshot? = _indexScans.value[chatId]

    /**
     * What this device already holds for [chatId], so the shell can decide whether to scan at all.
     *
     * Synchronous and local: the drive list draws from this before Telegram answers, and the list
     * screen uses [DriveCacheState.complete] to skip the walk it used to start on every visit.
     */
    fun cacheState(chatId: Long): DriveCacheState {
        val page = cache.loadPage(chatId)
        val scan = _indexScans.value[chatId]
        val saved = downloads.load().values.count { it.chatId == chatId }
        return DriveCacheState(
            chatId = chatId,
            cached = page != null,
            complete = page?.complete ?: false,
            fileCount = page?.files?.size ?: 0,
            cachedAtSeconds = page?.cachedAtSeconds ?: 0L,
            savedCount = saved,
            scanning = scan?.running ?: false,
            scanned = scan?.scanned ?: 0,
        )
    }

    /**
     * Re-reads only the newest page of [chatId] and merges it into what is on screen.
     *
     * This is the cheap refresh: one search, no walk, and it is what a pull-to-refresh and the live
     * message update both use. Rows older than the page are kept untouched, so a long drive does not
     * collapse to fifty files every time something is uploaded elsewhere.
     */
    fun refreshHead(chatId: Long, onResult: (String?) -> Unit) {
        scope.launch {
            val result = runCatching { refreshHeadNow(chatId) }
            val failure = result.exceptionOrNull()
            if (failure != null) SafeLog.w(TAG, "head refresh for $chatId failed", failure)
            deliver { onResult(failure?.message ?: failure?.let { it::class.simpleName }) }
        }
    }

    /** Every file this device has kept, newest first, including ones no longer in any drive. */
    fun savedFiles(): List<SavedFile> = downloads.load().values
        .sortedByDescending { it.completedAtSeconds }
        .map {
            SavedFile(
                remoteFileId = it.remoteFileId,
                fileName = it.fileName,
                localPath = storedPathOf(it).orEmpty(),
                sizeBytes = it.sizeBytes,
                completedAtSeconds = it.completedAtSeconds,
                chatId = it.chatId,
            )
        }

    /** Forgets one saved file and deletes the copy, leaving the drive's row alone. */
    fun deleteSavedFile(remoteFileId: String, onResult: (String?) -> Unit) {
        val record = downloads.record(remoteFileId)
        if (record == null) {
            deliver { onResult(null) }
            return
        }
        savedCopyPaths(record).forEach { path ->
            runCatching { removeFile(path) }
                .onFailure { SafeLog.w(TAG, "could not delete $path", it) }
        }
        downloads.forget(listOf(remoteFileId))
        _files.value[record.chatId]?.let { rows -> publishFiles(record.chatId, rows) }
        deliver { onResult(null) }
    }

    fun clearSavedFiles(onResult: (String?) -> Unit) {
        val records = downloads.load().values.toList()
        records.forEach { record ->
            savedCopyPaths(record).forEach { path ->
                runCatching { removeFile(path) }
                    .onFailure { SafeLog.w(TAG, "could not delete $path", it) }
            }
        }
        downloads.clear()
        _files.value.keys.toList().forEach { chatId ->
            val rows = _files.value[chatId].orEmpty()
            if (rows.any { it.localPath != null }) publishFiles(chatId, rows)
        }
        deliver { onResult(null) }
    }

    /**
     * Drops every cached listing and count, so the next visit rebuilds from the channel.
     *
     * Saved files are deliberately untouched: "clear the cache" is about what this device thinks
     * the channel holds, not about what the user downloaded.
     */
    fun clearCachedListings(onResult: (String?) -> Unit) {
        scope.launch {
            runCatching {
                _files.value.keys.toList().forEach { chatId -> cache.dropPage(chatId) }
                cache.clearDrives()
            }.onFailure { SafeLog.w(TAG, "could not clear the cached listings", it) }
            deliver { onResult(null) }
        }
    }

    /** Uploads that already finished, newest first, including failures from previous launches. */
    fun uploadHistory(): List<UploadRecord> = uploadRecords.load()

    fun dismissUploadRecord(localId: String) {
        uploadRecords.remove(localId)
    }

    fun clearUploadHistory(onResult: (String?) -> Unit) {
        uploadRecords.clear()
        deliver { onResult(null) }
    }

    /**
     * Re-sends an upload from the history, keeping its local id.
     *
     * Keeping the id is what makes one file read as one row rather than as a trail of attempts: the
     * history replaces its own entry, and the live list matches the retried row to the panel the
     * user is looking at.
     */
    fun retryRecordedUpload(localId: String, onResult: (String?) -> Unit) {
        val record = uploadRecords.load().firstOrNull { it.localId == localId }
        if (record == null) {
            deliver { onResult("这条上传记录已经不在了。") }
            return
        }
        if (!fileExists(record.localPath)) {
            deliver { onResult("原文件已被清理，请重新选择后再上传。") }
            return
        }
        uploadFile(
            localId = record.localId,
            localPath = record.localPath,
            fileName = record.fileName,
            mimeType = mimeTypeOf(record.fileName),
            width = 0,
            height = 0,
            durationSeconds = 0,
            chatId = record.chatId,
            folderPath = record.folderPath,
            // A retry keeps the file the user picked; the taken-date is not re-derived here.
            createdAtSeconds = 0,
            onResult = onResult,
        )
    }

    private fun publishScan(scan: IndexScanSnapshot) {
        _indexScans.value = _indexScans.value + (scan.chatId to scan)
    }

    /**
     * Reads the newest page of [chatId] and merges it into the published rows.
     *
     * The merge is "replace what the page covers, keep what is older". Replacing the whole list
     * would shrink a drive of thousands to the fifty rows of one response every time another device
     * added a file, which is the flicker this exists to avoid.
     */
    private suspend fun refreshHeadNow(chatId: Long) {
        val fetched = client.fetchDocuments(chatId, 0L, HEAD_PAGE_SIZE)
        // The page feeds the index accumulator as well: without it the end of this read cannot
        // refresh the channel's bookkeeping file, and the next cold start would read a stale index.
        index.note(chatId, fetched.documents)
        val documents = fetched.documents.filterNot { isInternalDocument(it) }
        // A page holding nothing but the bookkeeping messages says nothing about the files; writing
        // it would empty a drive that is merely holding a fresh backup at the top.
        if (documents.isEmpty() && fetched.documents.isNotEmpty()) return
        val head = documents.map { document -> snapshotOf(document) }
        val headOldest = head.minOfOrNull { it.messageId } ?: 0L
        val existing = _files.value[chatId].orEmpty()
        val kept = if (headOldest <= 0L) existing else existing.filter { it.messageId < headOldest }
        val merged = (head + kept).distinctBy { it.messageId }
        publishFiles(chatId, merged)

        val cached = cache.loadPage(chatId)
        val cachedOlder = cached?.files.orEmpty()
            .filter { headOldest <= 0L || it.messageId < headOldest }
        cache.storePage(
            chatId,
            IosDriveCache.CachedPage(
                chatId = chatId,
                newestMessageId = merged.maxOfOrNull { it.messageId } ?: 0L,
                oldestMessageId = merged.minOfOrNull { it.messageId } ?: 0L,
                // A cache that was complete stays complete: this read only replaced its head.
                complete = cached?.complete ?: (fetched.nextFromMessageId == 0L),
                cachedAtSeconds = currentTimeSeconds(),
                files = documents.map { document ->
                    document.toCached(
                        isSealedCaption(document.caption),
                        manifestOf(document.caption)?.folderPath.orEmpty(),
                    )
                } + cachedOlder,
            ),
        )
    }

    /**
     * Starts listening for changes in [chatId], once per drive.
     *
     * Telegram's update stream is the only way this build hears about a file another client added
     * or deleted without asking the server for the whole channel. The collector lives as long as
     * the session, which is the same lifetime as the list it keeps fresh.
     */
    private fun watchDrive(chatId: Long) {
        if (!watchedChats.add(chatId)) return
        scope.launch {
            client.messageChanges(chatId).collect { change ->
                when (change) {
                    is MessageChange.Updated -> scheduleHeadRefresh(chatId)
                    is MessageChange.Deleted -> dropRows(chatId, change.messageIds)
                }
            }
        }
    }

    /**
     * Coalesces a burst of updates into one head refresh.
     *
     * Uploading a folder of photos produces one update per file, and one search per file would be
     * worse than the walk this replaced. The delay also gives Telegram time to finish writing the
     * message before the page is read back.
     */
    private fun scheduleHeadRefresh(chatId: Long) {
        pendingHeadRefresh.remove(chatId)?.cancel()
        pendingHeadRefresh[chatId] = scope.launch {
            delay(HEAD_REFRESH_DELAY_MS)
            runCatching { refreshHeadNow(chatId) }
                .onFailure { SafeLog.w(TAG, "live refresh of $chatId failed", it) }
            pendingHeadRefresh.remove(chatId)
        }
    }

    /** Removes rows the server reported as deleted, and keeps the cache from resurrecting them. */
    private fun dropRows(chatId: Long, messageIds: List<Long>) {
        if (messageIds.isEmpty()) return
        val rows = _files.value[chatId].orEmpty()
        val removed = messageIds.toSet()
        val remaining = rows.filterNot { it.messageId in removed }
        if (remaining.size != rows.size) publishFiles(chatId, remaining)
        cache.forgetFiles(chatId, removed)
    }

    /** Creates an empty group so the user can upload into it before it has any files. */
    fun createGroup(chatId: Long, path: String, onResult: (String?) -> Unit) {
        val clean = fileGroups.normalise(path)
        if (clean == null) {
            deliver { onResult("Enter a name for the group.") }
            return
        }
        fileGroups.pin(chatId, clean)
        deliver { onResult(null) }
    }

    /**
     * Renames a group on this device only.
     *
     * The name lives in a local file, not in the channel: rewriting every manifest under the path
     * would mean re-uploading messages, which would change their ids and lose the files' place in
     * the list. So the rename is a display override, and another device keeps showing the path's
     * last segment until it renames too. Said plainly in the UI rather than hidden.
     */
    fun renameGroup(chatId: Long, path: String, name: String, onResult: (String?) -> Unit) {
        val clean = fileGroups.normalise(path)
        if (clean == null) {
            deliver { onResult("That group no longer exists.") }
            return
        }
        if (name.isBlank()) {
            deliver { onResult("Enter a name for the group.") }
            return
        }
        fileGroups.rename(chatId, clean, name)
        deliver { onResult(null) }
    }

    /** Hides an empty group the user created here; a group with files stays until they are moved. */
    fun deleteGroup(chatId: Long, path: String, onResult: (String?) -> Unit) {
        val clean = fileGroups.normalise(path)
        if (clean == null) {
            deliver { onResult("That group no longer exists.") }
            return
        }
        val direct = _files.value[chatId].orEmpty().count { it.folderPath == clean }
        if (direct > 0) {
            // Deleting the label would not move the files, so the group would reappear on the next
            // refresh - better to refuse than to pretend it worked.
            deliver { onResult("This group still holds $direct file(s). Move them out first.") }
            return
        }
        fileGroups.unpin(chatId, clean)
        deliver { onResult(null) }
    }

    // ------------------------------------------------------------ renaming and moving
    //
    // Everything a file's place depends on - its name and its folder - lives in the manifest inside
    // its caption. So a rename or a move is a caption edit, and it travels: Android and the desktop
    // build read the same field, which is the only way a folder tree can be shared between clients
    // without a server.

    /**
     * Renames one file.
     *
     * The extension is left alone when the user does not type one: a rename to "holiday" on a JPEG
     * would otherwise produce a file no viewer recognises, which reads as a corrupt download.
     */
    fun renameFile(chatId: Long, messageId: Long, name: String, onResult: (String?) -> Unit) {
        val typed = name.trim()
        if (typed.isEmpty()) {
            deliver { onResult("Enter a name.") }
            return
        }
        val target = _files.value[chatId].orEmpty().firstOrNull { it.messageId == messageId }
        if (target == null) {
            deliver { onResult("That file is no longer in this drive.") }
            return
        }
        val extension = target.fileName.substringAfterLast('.', "")
        val complete = when {
            typed.contains('.') -> typed
            extension.isEmpty() -> typed
            else -> "$typed.$extension"
        }
        scope.launch {
            val result = runCatching { rewritePlacement(chatId, listOf(target), rename = { complete }) }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Moves files into [destinationPath].
     *
     * One destination for the whole selection, because the only move a file list offers is "put
     * these where I am browsing" - a per-file target would need a picker per row.
     */
    fun moveFiles(
        chatId: Long,
        messageIds: List<Long>,
        destinationPath: String,
        onResult: (String?) -> Unit,
    ) {
        val destination = normaliseFolder(destinationPath)
        val rows = _files.value[chatId].orEmpty()
        val targets = messageIds.mapNotNull { id -> rows.firstOrNull { it.messageId == id } }
        if (targets.isEmpty()) {
            deliver { onResult("Nothing to move.") }
            return
        }
        scope.launch {
            val result = runCatching {
                rewritePlacement(chatId, targets, relocate = { destination })
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Renames a folder by rewriting every file beneath it.
     *
     * A folder is only a prefix on its files here, so this is the honest implementation: the new
     * name is applied to every caption under the path, which means the other clients see the rename
     * as well. The local display override is cleared, because keeping it would show the old name on
     * top of the new path.
     */
    fun renameFolder(chatId: Long, path: String, name: String, onResult: (String?) -> Unit) {
        val folder = normaliseFolder(path)
        if (folder.isEmpty()) {
            deliver { onResult("The drive root cannot be renamed.") }
            return
        }
        val leaf = name.trim()
        if (leaf.isEmpty() || leaf.contains('/')) {
            deliver { onResult("Enter a name without a slash.") }
            return
        }
        val parent = parentFolderOf(folder)
        relocateFolder(chatId, folder, parent, leaf, onResult)
    }

    /**
     * Moves a folder, and everything under it, into [destinationPath].
     *
     * [destinationPath] is the folder it should end up in, not the full new path: the leaf name is
     * kept. Empty means the drive root.
     */
    fun moveFolder(chatId: Long, path: String, destinationPath: String, onResult: (String?) -> Unit) {
        val folder = normaliseFolder(path)
        if (folder.isEmpty()) {
            deliver { onResult("The drive root cannot be moved.") }
            return
        }
        val leaf = leafNameOf(folder)
        val destination = normaliseFolder(destinationPath)
        if (destination == folder || destination.startsWith("$folder/")) {
            deliver { onResult("A folder cannot be moved inside itself.") }
            return
        }
        relocateFolder(chatId, folder, destination, leaf, onResult)
    }

    /**
     * The shared body of a rename and a move: the folder ends up at [destination]/[leafName].
     *
     * Both operations are the same edit - a different prefix on every file beneath the folder - so
     * they share one implementation instead of two that would drift.
     */
    private fun relocateFolder(
        chatId: Long,
        folder: String,
        destination: String,
        leafName: String,
        onResult: (String?) -> Unit,
    ) {
        val target = if (destination.isEmpty()) leafName else "$destination/$leafName"
        if (target == folder) {
            deliver { onResult(null) }
            return
        }
        val rows = _files.value[chatId].orEmpty()
        val targets = rows.filter { row ->
            normaliseFolder(row.folderPath).let { it == folder || it.startsWith("$folder/") }
        }
        // A folder with no files has nothing to rewrite, but its index entry still has to move, and
        // a folder the user can see must not answer "nothing happened".
        if (targets.isEmpty() && !fileGroups.groups(chatId).any { normaliseFolder(it.path) == folder }) {
            deliver { onResult("That folder no longer exists.") }
            return
        }
        scope.launch {
            val result = runCatching {
                rewritePlacement(
                    chatId,
                    targets,
                    relocate = { current ->
                        val here = normaliseFolder(current)
                        when {
                            here == folder -> target
                            here.startsWith("$folder/") -> target + here.removePrefix(folder)
                            else -> here
                        }
                    },
                )
                // The local index follows the path, and the override goes with it: a folder that
                // kept a display name pointing at a path that no longer exists would reappear
                // under its old name the next time it is listed.
                fileGroups.movePrefix(chatId, folder, target)
                fileGroups.rename(chatId, target, "")
            }
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(message) }
        }
    }

    /**
     * Rewrites the name and/or the folder of [targets] in their captions, then republishes them.
     *
     * A row with no manifest cannot be moved: its place in the drive was never written down, and
     * inventing one from the current listing would make the file jump the moment another client
     * rewrites it. Those rows are left alone rather than silently skipped from the result.
     */
    private suspend fun rewritePlacement(
        chatId: Long,
        targets: List<FileSnapshot>,
        rename: (String) -> String = { it },
        relocate: (String) -> String = { it },
    ) {
        val updated = HashMap<Long, FileSnapshot>()
        targets.forEach { row ->
            val manifest = manifestOf(row.caption) ?: return@forEach
            val sealed = isSealedCaption(row.caption)
            val next = manifest.copy(
                name = rename(manifest.name).ifEmpty { manifest.name },
                folderPath = normaliseFolder(relocate(manifest.folderPath)),
            )
            val caption = manifestCodec.encode(next, sealed)
            client.editCaption(chatId, row.messageId, caption)
            updated[row.messageId] = row.copy(
                caption = caption,
                fileName = next.name,
                folderPath = next.folderPath,
            )
        }
        if (updated.isEmpty()) return
        val rows = _files.value[chatId].orEmpty()
        publishFiles(chatId, rows.map { row -> updated[row.messageId] ?: row })
        // The cached page is drawn before the network answers, so it has to follow the caption or
        // the file would sit in the folder the user just moved it out of until the next refetch.
        val page = cache.loadPage(chatId) ?: return
        val patched = HashMap<Long, IosDriveCache.CachedFile>()
        page.files.forEach { cached ->
            val row = updated[cached.messageId] ?: return@forEach
            patched[cached.messageId] = cached.copy(
                fileName = row.fileName,
                caption = row.caption,
                folderPath = row.folderPath,
            )
        }
        cache.patchFiles(chatId, patched)
    }
    /**
     * Streams a download, reporting progress into [downloads] so the shell can observe it without
     * the caller having to keep a callback alive while the list scrolls.
     *
     * An encrypted file is opened here, not by the shell: the key never leaves this class, and the
     * path handed back is always a readable plaintext file. The decision is taken from the bytes -
     * [IosFileCrypto.looksEncrypted] - rather than from the caption, because a caption can be lost
     * (a message edited or forwarded without it) and handing out a container in that case would look
     * like a corrupt download to the user.
     *
     * The download only reaches `COMPLETED` after decryption succeeds. Reporting completion when
     * TDLib's transfer ends and then failing to open would leave a row that says it is saved and a
     * file that cannot be opened, which is worse than an honest failure.
     */
    fun downloadFile(
        remoteFileId: String,
        chatId: Long,
        messageId: Long,
        onResult: (String?, String?) -> Unit,
    ) {
        if (activeDownloads.containsKey(remoteFileId)) {
            deliver { onResult(null, "already downloading") }
            return
        }
        val job = scope.launch {
            runCatching {
                // Seed the row with the size the list already knows, so the bar has a real
                // denominator from the first frame instead of sitting at 0/0.
                val knownSize = knownFile(remoteFileId)?.sizeBytes ?: 0L
                updateDownload(remoteFileId) {
                    it.copy(
                        chatId = if (chatId != 0L) chatId else it.chatId,
                        messageId = if (messageId != 0L) messageId else it.messageId,
                        totalBytes = if (it.totalBytes > 0L) it.totalBytes else knownSize,
                        state = DownloadState.DOWNLOADING
                    )
                }
                var fetched: String? = null
                client.downloadDocument(remoteFileId).collect { event ->
                    when (event) {
                        is TelegramDownloadEvent.Progress -> updateDownload(remoteFileId) {
                            it.copy(
                                transferredBytes = event.transferredBytes,
                                totalBytes = event.totalBytes,
                                state = DownloadState.DOWNLOADING
                            )
                        }
                        is TelegramDownloadEvent.Completed -> fetched = event.localPath
                    }
                }
                val containerPath = fetched ?: error("the download produced no file")
                val readable = openIfSealed(remoteFileId, containerPath)
                // A plain download is left in TDLib's own cache - a directory the user cannot
                // browse, that the engine evicts when it likes, and whose absolute path changes on
                // reinstall. The previous build recorded that path's file name and then looked for
                // it in Documents: after a relaunch the record pointed at nothing, so every cached
                // picture was "not downloaded" and the viewer tried to fetch it again even with
                // the copy sitting on disk. Keep the promised copy in Documents like a sealed one.
                val saved = intoDownloadDirectory(readable, knownFile(remoteFileId)?.fileName)
                updateDownload(remoteFileId) {
                    it.copy(
                        transferredBytes = it.totalBytes,
                        state = DownloadState.COMPLETED,
                        localPath = saved
                    )
                }
            }.onSuccess {
                val path = _downloads.value[remoteFileId]?.localPath
                val known = knownFile(remoteFileId)
                if (path != null) {
                    runCatching {
                        downloads.record(
                            DownloadRecord(
                                remoteFileId = remoteFileId,
                                fileName = known?.fileName ?: path.substringAfterLast('/'),
                                // Both fields: the name survives a container change, the path is
                                // what still opens when the copy never left TDLib's cache.
                                localPath = path,
                                // The name, not the path: see storedPathOf.
                                storedName = path.substringAfterLast('/'),
                                sizeBytes = known?.sizeBytes
                                    ?: _downloads.value[remoteFileId]?.totalBytes
                                    ?: 0L,
                                completedAtSeconds = currentTimeSeconds(),
                                chatId = known?.chatId ?: 0L,
                            ),
                        )
                    }.onFailure { SafeLog.w(TAG, "could not record the download", it) }
                    // Republished, because the row is what decides between "download" and "open":
                    // without this the list would keep offering to fetch a file already on disk.
                    if (known != null) {
                        val rows = _files.value[known.chatId].orEmpty()
                        if (rows.any { it.messageId == known.messageId }) {
                            publishFiles(known.chatId, rows)
                        }
                    }
                }
                deliver { onResult(path, null) }
            }.onFailure { error ->
                // A pause or a cancel already said what happened; re-labelling the row FAILED would
                // turn a deliberate stop into an error the user cannot explain. The same applies to
                // the callback: it must not report a failure for something the user asked for.
                val stopped = _downloads.value[remoteFileId]?.state
                val deliberate = stopped == DownloadState.PAUSED ||
                    stopped == DownloadState.CANCELLED
                if (!deliberate) {
                    updateDownload(remoteFileId) { it.copy(state = DownloadState.FAILED) }
                }
                val message = if (deliberate) null else error.message
                deliver { onResult(null, message) }
            }
            activeDownloads.remove(remoteFileId)
        }
        activeDownloads[remoteFileId] = job
    }

    /**
     * A path the shell can hand to a viewer, decrypting the copy on disk when it is still sealed.
     *
     * Needed because a saved copy can be a container: downloads recorded by a build that wrote the
     * encrypted bytes under their `.tde` name, or a container that a previous release left in the
     * downloads directory. The viewer cannot do anything with those bytes - Quick Look has no
     * decoder for them and the video player reads a header that is not there - so the sealing is
     * undone here, once, and the record is rewritten to point at the readable copy.
     *
     * `(null, null)` means "nothing on this device yet": the caller starts a download. An error
     * means the copy exists but cannot be opened, which is a message for the user, not a download.
     */
    fun prepareView(remoteFileId: String, onResult: (String?, String?) -> Unit) {
        val record = runCatching { downloads.record(remoteFileId) }.getOrNull()
        val candidate = record?.let { storedPathOf(it) }
            // A record can still name a copy that was never moved out of TDLib's cache, or one from
            // before a container change: its absolute path is only trusted while it still opens.
            ?: record?.localPath?.takeIf { it.isNotEmpty() && fileExists(it) }
            ?: _downloads.value[remoteFileId]
                ?.localPath
                ?.takeIf { it.isNotEmpty() && fileExists(it) }
            // Last resort for a save whose record was pruned or never written: the file itself can
            // still be sitting in the downloads directory under its own name.
            ?: findDownloadedCopy(remoteFileId)
        if (candidate == null) {
            deliver { onResult(null, null) }
            return
        }
        if (!fileCrypto.looksEncrypted(candidate)) {
            deliver { onResult(candidate, null) }
            return
        }
        scope.launch {
            val outcome = runCatching {
                val readable = openIfSealed(remoteFileId, candidate)
                if (readable != candidate) {
                    val known = knownFile(remoteFileId)
                    runCatching {
                        downloads.record(
                            DownloadRecord(
                                remoteFileId = remoteFileId,
                                fileName = known?.fileName ?: readable.substringAfterLast('/'),
                                localPath = readable,
                                storedName = readable.substringAfterLast('/'),
                                sizeBytes = known?.sizeBytes ?: fileSize(readable),
                                completedAtSeconds = record?.completedAtSeconds ?: currentTimeSeconds(),
                                chatId = known?.chatId ?: record?.chatId ?: 0L,
                            ),
                        )
                    }.onFailure { SafeLog.w(TAG, "could not rewrite the download record", it) }
                    if (known != null) {
                        val rows = _files.value[known.chatId].orEmpty()
                        if (rows.any { it.messageId == known.messageId }) {
                            publishFiles(known.chatId, rows)
                        }
                    }
                }
                readable
            }
            val message = outcome.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(outcome.getOrNull(), message) }
        }
    }

    /**
     * Returns a path that can be opened, decrypting into the downloads directory when needed.
     *
     * Fragments of the transfer are reported through [DownloadSnapshot] while the container is
     * opened so the bar keeps moving: decryption of a large video is not instant, and a bar that
     * reaches 100% and then sits there reads as a hang.
     *
     * The container itself is left in place. It belongs to TDLib's cache, which the engine evicts on
     * its own schedule; deleting a file the engine believes it owns is how you get an inconsistent
     * cache and a re-download of everything.
     */
    private fun openIfSealed(remoteFileId: String, containerPath: String): String {
        if (!fileCrypto.looksEncrypted(containerPath)) return containerPath

        val key = wrappedKeys.get(CryptoKeys.CONTENT)
            ?: throw IllegalStateException(
                "This file is encrypted and this device has no key for it. " +
                    "Restore the key backup to open it."
            )

        makeDirectory(directories.downloads)
        val name = _files.value.values.asSequence()
            .flatten()
            .firstOrNull { it.remoteFileId == remoteFileId }
            ?.fileName
            ?.takeIf { it.isNotBlank() }
            ?: "download"
        val target = uniquePath(directories.downloads, name)
        fileCrypto.decryptFile(
            key = key,
            sourcePath = containerPath,
            targetPath = target,
            onProgress = { plainBytes ->
                updateDownload(remoteFileId) {
                    it.copy(
                        // The numerator is plaintext and the denominator is the container's total,
                        // so the last frames are under-reported rather than the bar overshooting.
                        transferredBytes = plainBytes.coerceAtMost(it.totalBytes),
                        state = DownloadState.DOWNLOADING,
                    )
                }
            },
        )
        return target
    }

    /**
     * A path in [directory] that does not exist yet.
     *
     * Numbers the copy instead of overwriting: downloading the same file twice is a normal thing to
     * do, and silently replacing the first download would delete a file the user may still be using.
     */
    private fun uniquePath(directory: String, name: String): String {
        val first = "$directory/$name"
        if (!fileExists(first)) return first
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        var index = 2
        while (true) {
            val candidate = "$directory/$stem ($index)$suffix"
            if (!fileExists(candidate)) return candidate
            index++
        }
    }

    /**
     * A path inside [IosStorageDirectories.downloads] for a finished download.
     *
     * A sealed file has already been written into Documents by [openIfSealed] and comes back
     * unchanged. A plain file still sits in TDLib's cache, so it is copied out under its own name -
     * the same promise "已下载到本机" gives. Returns the original when the copy fails, so a full
     * disk still opens the file that is actually on the phone.
     */
    private fun intoDownloadDirectory(readable: String, fileName: String?): String {
        if (readable.startsWith(directories.downloads + "/")) return readable
        val name = fileName?.takeIf { it.isNotBlank() } ?: readable.substringAfterLast('/')
        makeDirectory(directories.downloads)
        val target = uniquePath(directories.downloads, name)
        return if (copyFile(readable, target)) target else readable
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
        folderPath: String,
        createdAtSeconds: Int,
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
                folderPath = folderPath,
                createdAtSeconds = createdAtSeconds,
            )
        }
        scope.launch {
            val failure = runCatching {
                sendOne(
                    localId = localId,
                    localPath = localPath,
                    fileName = fileName,
                    mimeType = mimeType,
                    width = width,
                    height = height,
                    durationSeconds = durationSeconds,
                    chatId = chatId,
                    folderPath = folderPath,
                    createdAtSeconds = createdAtSeconds,
                )
            }.exceptionOrNull()
            if (failure != null) {
                // Full stack, not just the message: the interesting frames are which of the three
                // stages threw - sealing, constructing the input document, or the send itself.
                // The TDLib error code is repeated in the text because TelegramException keeps it out
                // of the message, and 400 (rejected) and 500 (retryable) lead to opposite decisions.
                val code = (failure as? TelegramException)?.code
                SafeLog.e(TAG, "upload $localId failed: $fileName (code=$code)", failure)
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

    /**
     * Seals a file when encryption is on, builds the caption, and sends one message.
     *
     * Pulled out of [uploadFile] so the retry path reuses it: a retry has to take the same decision
     * about sealing as the first attempt, and duplicating that logic is how one of the two paths
     * ends up uploading plaintext into a drive the user believes is encrypted.
     *
     * Three things change when the file is sealed, and all three matter:
     *
     * - The bytes sent are the container, so the file name gets a `.tde` suffix. TDLib infers the
     *   media type from the path, and a `.mp4` name over encrypted bytes would be stored as a video
     *   whose preview generation then fails on garbage.
     * - The MIME type becomes `application/octet-stream` for the same reason.
     * - `sizeBytes` in the manifest stays the *plaintext* size, because that is what the list shows
     *   and what a download of the plaintext will produce. The container is larger by design, and
     *   reporting that would make every encrypted file look bigger than it is.
     *
     * The staging copy is deleted once the client confirms the bytes are on the server, and only
     * then. Deleting it on every path - including "TDLib accepted the message", which happens before
     * any byte moves - pulled the file out from under the transfer: the channel ended up with a
     * message that never received its content, so the upload looked like it vanished. A plain
     * upload never showed this because it reads the user's own file, which stays on disk.
     *
     * When confirmation does not arrive the container is recorded in settings and cleared on the
     * next launch, which bounds the leftover without ever deleting a file TDLib may still need.
     */
    private suspend fun sendOne(
        localId: String,
        localPath: String,
        fileName: String,
        mimeType: String,
        width: Int,
        height: Int,
        durationSeconds: Int,
        chatId: Long,
        folderPath: String,
        createdAtSeconds: Int,
    ) {
        val plainSize = runCatching { fileSizeOf(localPath) }.getOrDefault(0L)
        require(plainSize > 0L) { "cannot upload a missing or empty file" }

        // Same gate as the JVM transfer path: a sealed upload requires both the switch and a
        // passphrase backup. See IosSettings for why the backup cannot be optional.
        val encrypt = settings.shouldEncryptUploads()
        val effectiveMime = mimeType.ifEmpty { mimeTypeOf(fileName) }
        // Logged before anything can fail. A sealed upload that dies inside TDLib leaves no other
        // trace, and these five values are what decide which branch below runs and whether the
        // caption later fits.
        SafeLog.d(
            TAG,
            "sendOne start: encrypt=$encrypt plainBytes=$plainSize mime=$effectiveMime " +
                "chat=$chatId folder=${folderPath.ifEmpty { "<root>" }}",
        )
        val nowMillis = currentTimeSeconds() * 1000L
        val manifest = RemoteFileManifest(
            fileId = newFileId(),
            name = fileName,
            // Carried in the caption rather than in a local index: this is what lets the Android
            // build's groups show up here, and what lets a group made here show up there.
            folderPath = folderPath,
            folderId = null,
            mimeType = effectiveMime,
            sizeBytes = plainSize,
            contentHash = null,
            hidden = false,
            archived = false,
            favorite = false,
            trashedAt = null,
            encrypted = encrypt,
            createdAt = if (createdAtSeconds > 0) createdAtSeconds.toLong() * 1000L else nowMillis,
            modifiedAt = nowMillis,
            width = width.takeIf { it > 0 },
            height = height.takeIf { it > 0 },
            durationMs = durationSeconds.takeIf { it > 0 }?.toLong()?.times(1000L),
        )
        val caption = manifestCodec.encode(manifest, encrypt)
        // Telegram caps a media caption at 1024 characters. A sealed manifest is the JSON manifest
        // after AES-GCM, base64 and the "tde1:" prefix - roughly a third larger than the plain one -
        // so a long name plus a deep folder path is the case where this stops fitting. Reported here
        // because TDLib answers a too-long caption with a generic 400 that names no field.
        if (caption.length > 1024) {
            SafeLog.w(
                TAG,
                "caption is ${caption.length} chars, over Telegram's 1024 limit; " +
                    "this send is expected to be rejected",
            )
        } else {
            SafeLog.d(TAG, "caption ${caption.length} chars (encrypted=$encrypt)")
        }

        var staging: String? = null
        var stagingSafeToDelete = false
        try {
            val uploadPath: String
            val uploadName: String
            val uploadMime: String
            if (encrypt) {
                val stagingDir = directories.datastore + "/staging"
                makeDirectory(stagingDir)
                val sealed = "$stagingDir/${manifest.fileId}.tde"
                staging = sealed
                val key = wrappedKeys.getOrCreate(CryptoKeys.CONTENT)
                fileCrypto.encryptFile(
                    key = key,
                    sourcePath = localPath,
                    targetPath = sealed,
                    randomBytes = { size -> secureRandom.nextBytes(size) },
                )
                val sealedBytes = runCatching { fileSizeOf(sealed) }.getOrDefault(-1L)
                SafeLog.d(TAG, "sealed ${manifest.fileId}: $plainSize -> $sealedBytes bytes")
                require(sealedBytes > 0L) { "sealing produced no bytes at $sealed" }
                // Named by the file id, not the original name: the name already travels in the
                // caption, and putting the user's filename on a Telegram document would leak it
                // into the chat's file list.
                uploadPath = sealed
                uploadName = manifest.fileId + ".tde"
                uploadMime = "application/octet-stream"
            } else {
                uploadPath = localPath
                uploadName = fileName
                uploadMime = effectiveMime
            }

            // A sealed payload is never a photo or a video, so it goes out as a document; the
            // dimension hints would be meaningless and TDLib would reject a 0x0 video anyway.
            val kind = if (encrypt) {
                TelegramMediaKind.DOCUMENT
            } else {
                TelegramMediaKind.fromMimeType(uploadMime)
            }

            client.uploadMedia(
                chatId = chatId,
                localPath = uploadPath,
                fileName = uploadName,
                mimeType = uploadMime,
                caption = caption,
                kind = kind,
                width = if (encrypt) 0 else width,
                height = if (encrypt) 0 else height,
                durationSeconds = if (encrypt) 0 else durationSeconds,
            ).collect { event ->
                when (event) {
                    is TelegramUploadEvent.Started -> updateUpload(localId) {
                        it.copy(state = UploadState.UPLOADING)
                    }
                    is TelegramUploadEvent.Progress -> updateUpload(localId) {
                        it.copy(
                            state = UploadState.UPLOADING,
                            // Reported against the plaintext denominator so a sealed file does
                            // not appear to start at 90% and crawl. The container is a percent
                            // or so larger than the payload.
                            transferredBytes = scaleToPlain(
                                event.transferredBytes,
                                event.totalBytes,
                                plainSize,
                            ),
                            totalBytes = if (event.totalBytes > 0) plainSize else it.totalBytes,
                        )
                    }
                    is TelegramUploadEvent.Completed -> {
                        stagingSafeToDelete = event.uploadedConfirmed
                        // The message id is the proof the send landed; a channel that later looks
                        // empty can then be compared against this line rather than re-guessed.
                        SafeLog.d(
                            TAG,
                            "sent ${manifest.fileId}: messageId=${event.document.messageId} " +
                                "remoteId=${event.document.remoteFileId} " +
                                "confirmed=${event.uploadedConfirmed} " +
                                "name=${event.document.fileName}",
                        )
                        if (event.document.remoteFileId.isEmpty()) {
                            SafeLog.w(
                                TAG,
                                "sent ${manifest.fileId} without a remote id; " +
                                    "the row will need a list refresh to become downloadable",
                            )
                        }
                        insertUploaded(chatId, event.document)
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
        } finally {
            val leftover = staging
            if (leftover != null) {
                if (stagingSafeToDelete) {
                    fileCrypto.discard(leftover)
                } else {
                    settings.addStagingLeftover(leftover)
                    SafeLog.w(
                        TAG,
                        "upload did not confirm; keeping $leftover for the next launch to clear",
                    )
                }
            }
        }
    }

    /**
     * Maps a container's byte counts onto the plaintext denominator.
     *
     * Only used for the progress bar. When TDLib has not reported a total there is nothing to
     * scale by, so the raw figure passes through and the bar sits at 0 until the first real
     * report - which is the same behaviour as before, and better than dividing by zero.
     */
    private fun scaleToPlain(transferred: Long, container: Long, plain: Long): Long {
        if (container <= 0L || plain <= 0L) return transferred
        return (transferred.toDouble() / container.toDouble() * plain.toDouble()).toLong()
            .coerceIn0(plain)
    }

    private fun Long.coerceIn0(max: Long): Long = coerceAtLeast(0L).coerceAtMost(max)

    /** A random 32-hex-character id, the same shape the JVM entities use. */
    private fun newFileId(): String {
        val bytes = secureRandom.nextBytes(16)
        return buildString(32) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xFF
                append(HEX[value ushr 4])
                append(HEX[value and 0x0F])
            }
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
            folderPath = "",
            createdAtSeconds = 0,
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
        val remoteFileId = _files.value[chatId].orEmpty()
            .firstOrNull { it.messageId == messageId }
            ?.remoteFileId
        scope.launch {
            // A thumbnail this app made itself wins over TDLib's, because TDLib has none for the
            // two cases that matter here: a sealed file (its bytes are a container, not an image)
            // and a file this app uploaded (Telegram generates the preview server-side, which takes
            // a round trip and never arrives for an octet-stream). The copy was written when the
            // upload finished, so an upload shows a preview without ever being downloaded.
            if (remoteFileId != null) {
                thumbnailBytes(remoteFileId)?.let { stored ->
                    deliver { onResult(stored.base64Encode(), null) }
                    return@launch
                }
            }
            val result = runCatching { client.fetchThumbnail(chatId, messageId) }
            val fetched = result.getOrNull()?.takeIf { it.isNotEmpty() }
            // Kept, so the next screen that asks for this row answers from disk instead of
            // waiting on TDLib again - and keeps answering after a relaunch.
            if (fetched != null && remoteFileId != null) storeThumbnail(remoteFileId, fetched)
            val encoded = fetched?.base64Encode()
            val message = result.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            deliver { onResult(encoded, message) }
        }
    }

    /**
     * Keeps a small preview for [remoteFileId], overwriting any earlier one.
     *
     * Written by the shell, which is the only side that can decode an image or pull a frame out of
     * a video. Kept beside the drive's other local state and keyed by the remote id, so the copy
     * survives a relaunch and still answers for a file this device never downloaded.
     */
    fun storeThumbnail(remoteFileId: String, data: ByteArray) {
        if (remoteFileId.isBlank() || data.isEmpty()) return
        runCatching {
            val directory = directories.thumbnails
            makeDirectory(directory)
            writeBytes("$directory/${thumbnailFileName(remoteFileId)}", data)
        }.onFailure { SafeLog.w(TAG, "could not store a thumbnail", it) }
    }

    private fun thumbnailBytes(remoteFileId: String): ByteArray? {
        val path = "${directories.thumbnails}/${thumbnailFileName(remoteFileId)}"
        val bytes = readBytes(path) ?: return null
        return bytes.takeIf { it.isNotEmpty() }
    }

    private fun thumbnailFileName(remoteFileId: String): String =
        remoteFileId.filter { it.isLetterOrDigit() || it == '_' || it == '-' } + ".thumb"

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
            folderPath = pending.folderPath,
            createdAtSeconds = pending.createdAtSeconds,
            onResult = onResult,
        )
    }

    /**
     * Everything the list needs to know about a row, resolved from its caption.
     *
     * The caption is the record, not a label: a file is named `<fileId>.tde` on Telegram once it is
     * sealed, so `document.fileName` would show a hex string instead of the user's name. When a
     * manifest is present its `name`, `mimeType` and `sizeBytes` win, because those describe the
     * file the user actually has, while the document describes the container.
     *
     * A caption that is neither prefix - a message typed by hand, or a file from another app in the
     * same channel - is not treated as opaque or locked: it simply has no manifest, so the document's
     * own fields are the truth.
     */
    private fun manifestOf(caption: String): RemoteFileManifest? = manifestCodec.decode(caption)

    /** The manifest's "date taken", converted from millis; the message date when it is absent. */
    private fun manifestCreatedAtSeconds(manifest: RemoteFileManifest?, fallbackSeconds: Int): Int {
        val created = manifest?.createdAt ?: 0L
        return if (created > 0L) (created / 1000L).toInt() else fallbackSeconds
    }

    private fun isSealedCaption(caption: String): Boolean = manifestCodec.isEncryptedManifest(caption)

    /**
     * True for the app's own bookkeeping messages: the key backup, the folder index and the drive
     * index.
     *
     * Matched on both the name and the caption marker. The name is what this build writes, the
     * marker survives a rename by another client, and a file the user uploaded that merely happens
     * to be called something else is not swept up. The names are the same ones the client counts
     * separately, so a drive's badge and its list agree.
     *
     * The drive index has to be in this list even though it is read: it is a listing of the other
     * messages, and showing it as a row would put a file in the drive that the drive does not have.
     */
    private fun isInternalDocument(document: RemoteDocument): Boolean =
        document.fileName == RemoteFolderState.FILE_NAME ||
            document.fileName == PortableKeyBackupCodec.BACKUP_FILE_NAME ||
            document.fileName == IndexSnapshotFile.FILE_NAME ||
            document.caption.startsWith(KEY_BACKUP_MARKER) ||
            document.caption.startsWith(FOLDER_INDEX_MARKER) ||
            document.caption.startsWith(IndexSnapshotFile.MARKER)

    private fun isLockedCaption(caption: String): Boolean = manifestCodec.isLocked(caption)

    /**
     * Rebuilds a row from the cached copy, preferring the manifest inside the caption.
     *
     * The cached row was written from the *document*, so for a sealed file its name is the container
     * (`<id>.tde`) and its type is `application/octet-stream`. Drawing that on a cold start is why an
     * encrypted file looked wrong until "重新扫描频道" refetched it and the network path rebuilt the row
     * from the manifest. The caption is cached too, so the same reconstruction is possible offline -
     * there is no need to wait for the network to know what the file is called.
     */
    private fun IosDriveCache.CachedFile.toSnapshot(chatId: Long): FileSnapshot {
        val manifest = manifestOf(caption)
        val name = manifest?.name ?: fileName.removeSuffix(SEALED_SUFFIX)
        val sealed = encrypted || isSealedCaption(caption)
        return FileSnapshot(
            chatId = chatId,
            messageId = messageId,
            remoteFileId = remoteFileId,
            fileName = name,
            // A sealed row's MIME is the container's, which says nothing about the file: take the
            // manifest's, and fall back to the extension of the name we just recovered.
            mimeType = manifest?.mimeType ?: if (sealed) mimeTypeOf(name) else mimeType,
            sizeBytes = manifest?.sizeBytes ?: sizeBytes,
            caption = caption,
            dateSeconds = dateSeconds,
            createdAtSeconds = manifestCreatedAtSeconds(manifest, dateSeconds),
            width = manifest?.width ?: 0,
            height = manifest?.height ?: 0,
            durationSeconds = manifest?.durationMs?.let { (it / 1000L).toInt() } ?: 0,
            encrypted = sealed,
            // Whether a key is present is a live question, so it is asked now rather than cached.
            locked = manifest == null && isLockedCaption(caption),
            folderPath = manifest?.folderPath ?: folderPath,
            folderId = manifest?.folderId,
            trashedAt = manifest?.trashedAt,
        )
    }

    /**
     * Turns a Telegram message into a list row, preferring the manifest over the document.
     *
     * Everything that differs between a plain and a sealed upload is reconciled here so the rest of
     * the class never has to ask "but is this one encrypted?": [FileSnapshot.encrypted] and
     * [FileSnapshot.locked] are filled in from the caption, the name comes from the manifest when
     * one is readable, and the size is the plaintext size rather than the container's.
     *
     * A sealed caption whose key is missing decodes to nothing, so the name falls back to the
     * document's - which is the file id, not the user's name. Showing that is deliberate: it says
     * the name is unavailable rather than inventing one, and the row is marked locked so the shell
     * offers the restore flow instead of an open that would fail.
     */
    private fun snapshotOf(document: RemoteDocument): FileSnapshot {
        val manifest = manifestOf(document.caption)
        val sealed = isSealedCaption(document.caption)
        val locked = sealed && manifest == null && isLockedCaption(document.caption)
        val name = manifest?.name ?: document.fileName.removeSuffix(SEALED_SUFFIX)
        return FileSnapshot(
            chatId = document.chatId,
            messageId = document.messageId,
            remoteFileId = document.remoteFileId,
            fileName = name,
            mimeType = manifest?.mimeType ?: document.mimeType,
            sizeBytes = manifest?.sizeBytes ?: document.sizeBytes,
            caption = document.caption,
            dateSeconds = document.dateSeconds,
            createdAtSeconds = manifestCreatedAtSeconds(manifest, document.dateSeconds),
            width = manifest?.width ?: 0,
            height = manifest?.height ?: 0,
            durationSeconds = manifest?.durationMs?.let { (it / 1000L).toInt() } ?: 0,
            encrypted = sealed || (manifest?.encrypted ?: false),
            locked = locked,
            // Grouping is read straight out of the manifest the other clients already write, so a
            // drive filled by the Android build shows its groups here without any migration.
            folderPath = manifest?.folderPath.orEmpty(),
            folderId = manifest?.folderId,
            trashedAt = manifest?.trashedAt,
        )
    }

    private fun insertUploaded(chatId: Long, document: RemoteDocument) {
        val snapshot = snapshotOf(document)
        val existing = _files.value[chatId].orEmpty()
        // Newest first, and a duplicate message id (a re-send that reused the same file) replaces
        // its old row instead of appearing twice.
        val merged = (listOf(snapshot) + existing.filterNot { it.messageId == snapshot.messageId })
        publishFiles(chatId, merged)
        runCatching {
            val page = cache.loadPage(chatId)
            val files = buildList {
                document.toCached(isSealedCaption(document.caption), manifestOf(document.caption)?.folderPath.orEmpty()).let { add(it) }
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
        val stamped = attachTrashState(attachDownloaded(files))
        _files.value = _files.value + (chatId to stamped)
        // Trashed rows stay in this map and are hidden from the subscriber: the trash view reads it,
        // the drive list must never see them.
        dispatch { it.onFilesChanged(chatId, stamped.filter { row -> row.trashedAt == null }) }
    }

    /** Applies the local trash stamps to rows whose caption left them unstamped. */
    private fun attachTrashState(files: List<FileSnapshot>): List<FileSnapshot> {
        if (files.isEmpty()) return files
        val stamps = trashIndex.load()
        if (stamps.isEmpty()) return files
        return files.map { file ->
            if (file.trashedAt != null) return@map file
            val stamp = stamps[file.messageId]?.trashedAt ?: return@map file
            file.copy(trashedAt = stamp)
        }
    }

    /**
     * Stamps every row with the copy this device already holds.
     *
     * Done at publish time rather than inside [snapshotOf] because the answer changes for reasons
     * the channel never hears about - a download finishing, a saved file being deleted from the
     * Files app - and a snapshot built once at fetch time would keep saying "not downloaded".
     */
    private fun attachDownloaded(files: List<FileSnapshot>): List<FileSnapshot> {
        if (files.isEmpty()) return files
        val saved = downloads.load()
        if (saved.isEmpty()) return files
        return files.map { file ->
            val record = saved[file.remoteFileId] ?: return@map file
            // A record whose copy is gone reads as "not downloaded" instead of as a path into a
            // container this install no longer has.
            val path = readablePathOf(record) ?: return@map file.copy(localPath = null)
            if (file.localPath == path) file else file.copy(localPath = path)
        }
    }

    /**
     * The absolute path of a saved copy, or null when the copy is no longer where it was.
     *
     * Records keep the file's name rather than its directory: iOS hands the app a new container on
     * reinstall, so an absolute path written by the previous build points into a directory that is
     * gone - which is how "the file I downloaded cannot be opened any more" happened after an
     * overwrite install. Joining the directory at read time also makes a copy the user deleted in the
     * Files app read as "not downloaded", which is the truth.
     */
    private fun storedPathOf(record: DownloadRecord): String? {
        val name = record.storedName.ifEmpty { record.localPath.substringAfterLast('/') }
        if (name.isBlank()) return null
        val path = "${directories.downloads}/$name"
        return if (fileExists(path)) path else null
    }

    /** The readable copy a record owns: its stored name first, then the absolute path it named
     * (a copy that never left TDLib's cache, or one from before a container change). */
    private fun readablePathOf(record: DownloadRecord): String? =
        storedPathOf(record) ?: record.localPath.takeIf { it.isNotEmpty() && fileExists(it) }

    /** Every readable copy a record can still own: the one in Documents and, if distinct, its
     * absolute path (a copy that never left TDLib's cache). Used when the user deletes a save. */
    private fun savedCopyPaths(record: DownloadRecord): List<String> {
        val stored = storedPathOf(record)
        val absolute = record.localPath.takeIf { it.isNotEmpty() && it != stored && fileExists(it) }
        return listOfNotNull(stored, absolute)
    }

    /**
     * A copy of [remoteFileId] that is in the downloads directory, found without a record.
     *
     * The record is the fast path, but it is pruned when the file behind it cannot be found and a
     * new download then writes the same picture again: the bytes were already there, under the
     * list's own file name or the `" (n)"` copy [uniquePath] makes. Matching only those two
     * shapes keeps a different picture with a similar name from being handed back.
     */
    private fun findDownloadedCopy(remoteFileId: String): String? {
        val name = knownFile(remoteFileId)?.fileName?.takeIf { it.isNotBlank() } ?: return null
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        val prefix = "$stem ("
        val names = listFileNames(directories.downloads)
        val exact = names.firstOrNull { it == name }
        val numbered = names.filter { candidate ->
            candidate.startsWith(prefix) &&
                candidate.endsWith(suffix) &&
                candidate.length > prefix.length + suffix.length &&
                candidate.substring(prefix.length, candidate.length - suffix.length).all { it.isDigit() }
        }.minByOrNull { it.length }
        val best = exact ?: numbered ?: return null
        val path = "${directories.downloads}/$best"
        return if (fileExists(path)) path else null
    }

    /** The row for a remote file that is already on screen in some drive, if there is one. */
    private fun knownFile(remoteFileId: String): FileSnapshot? {
        for (rows in _files.value.values) {
            rows.firstOrNull { it.remoteFileId == remoteFileId }?.let { return it }
        }
        return null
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
        // Recorded on the transition, not on every progress tick: a terminal state is reached once,
        // and rewriting the history file per byte would be worse than the log this is meant to help.
        val finished = next.state == UploadState.COMPLETED ||
            next.state == UploadState.FAILED ||
            next.state == UploadState.CANCELLED
        if (finished && current?.state != next.state) {
            uploadRecords.put(
                UploadRecord(
                    localId = next.localId,
                    chatId = next.chatId,
                    fileName = next.fileName,
                    localPath = next.localPath,
                    sizeBytes = next.totalBytes,
                    state = next.state.name,
                    message = next.message,
                    finishedAtSeconds = currentTimeSeconds(),
                    folderPath = next.folderPath,
                ),
            )
        }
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
        // Cancelling the coroutine only stops this process from watching; TDLib keeps pulling
        // bytes until it is told otherwise, which is a download the user believed they stopped.
        scope.launch { runCatching { client.cancelDownload(remoteFileId) } }
    }

    /**
     * Stops a running download and keeps what has already arrived.
     *
     * The bytes stay in TDLib's file directory, and [downloadFile] for the same id resumes from
     * there rather than from zero - the same mechanics a cancel uses, but the row stays visible and
     * says PAUSED instead of looking like it failed.
     */
    fun pauseDownload(remoteFileId: String) {
        val running = activeDownloads.remove(remoteFileId)
        updateDownload(remoteFileId) { it.copy(state = DownloadState.PAUSED) }
        scope.launch {
            runCatching { client.cancelDownload(remoteFileId) }
            running?.cancel()
        }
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
    /**
     * Nothing has answered yet: TDLib has not reported its first state, or this install has
     * never had credentials to start it with. Distinct from WAITING_FOR_PHONE_NUMBER, which is a
     * real answer from Telegram - the shell must not show the sign-in form for this one while a
     * saved session is still being restored.
     */
    val isUninitialized: Boolean get() = status == AuthStatus.UNINITIALIZED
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

enum class ConnectionSnapshot {
    WAITING_FOR_NETWORK, CONNECTING, UPDATING, READY;

    /**
     * The one line the home screen's ledger card puts next to the dot.
     *
     * Spelled here rather than in Swift: a Kotlin enum crosses into Swift as a class with static
     * members, not as a Swift enum, so the shell could only switch over its `name` string - and
     * that string is the identifier, not something to show a user.
     */
    val label: String
        get() = when (this) {
            WAITING_FOR_NETWORK -> "等待网络"
            CONNECTING -> "正在连接"
            UPDATING -> "同步中"
            READY -> "已连接频道"
        }

    /** True while TDLib can carry a request; the card draws the dot green for this one. */
    val connected: Boolean get() = this == READY
}

enum class DownloadState { QUEUED, DOWNLOADING, COMPLETED, FAILED, CANCELLED, PAUSED }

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
    val durationSeconds: Int = 0,
    /**
     * The group this upload belongs to, carried through so a retry lands in the same place.
     *
     * Empty means the drive root. Without it a retried upload would silently reappear at the root,
     * which looks like the group was lost rather than like the retry worked.
     */
    val folderPath: String = "",
    /** The "date taken" the shell read off the file; 0 means the upload time. Kept for retries. */
    val createdAtSeconds: Int = 0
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
    val dateSeconds: Int,
    /**
     * When the file was taken/created, from the manifest's `ct` (the gallery's date bucket, the
     * same field the Android build groups on). Falls back to the message date when a row carries
     * no manifest, which is the only date a plain message has.
     */
    val createdAtSeconds: Int = dateSeconds,
    val width: Int = 0,
    val height: Int = 0,
    val durationSeconds: Int = 0,
    /**
     * Whether the bytes on Telegram are a container rather than the file itself.
     *
     * Taken from the manifest inside the caption, not guessed from the MIME type: an encrypted
     * upload deliberately goes out as `application/octet-stream`, but so does a zip the user
     * uploaded without encryption, and only one of those needs a key to open.
     */
    val encrypted: Boolean = false,
    /**
     * True when the caption is sealed and this device holds no content key.
     *
     * Distinct from [encrypted] because the row is still worth listing - the name and size come
     * from the manifest, which is readable - but opening it would fail. Telling the user that
     * before they tap is the whole point of carrying the flag this far.
     */
    val locked: Boolean = false,
    /**
     * The folder this file belongs to, as recorded in its manifest by whichever client uploaded it.
     * Empty means the drive root.
     *
     * Read-only on purpose: it comes from the channel, so a group created or renamed on another
     * device shows up here without this build having to keep an index of its own.
     */
    val folderPath: String = "",
    val folderId: String? = null,
    /**
     * When this file was moved to the trash, or null while it is live.
     *
     * A stamped row stays in the facade's list so the trash view can show it; it is filtered out of
     * everything the drive lists publish, which is what "move to trash" has to mean.
     */
    val trashedAt: Long? = null,
    /**
     * The readable copy of this file on this device, or null when it has not been downloaded here.
     *
     * Filled from [IosDownloadHistory] when a list is published, so the shell can offer "open"
     * instead of "download" for a file it already holds - including after a relaunch, which is what
     * "the files I downloaded are gone" meant.
     */
    val localPath: String? = null,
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

/**
 * Progress of one drive's full index scan.
 *
 * [scanned] counts files found so far, which is the only number that can be known while walking:
 * Telegram has no "how many messages" call, so the total is whatever the walk ends up finding and
 * a percentage would have to invent a denominator.
 */
data class IndexScanSnapshot(
    val chatId: Long,
    val scanned: Int,
    /** True once the walk reached the end of the channel. */
    val done: Boolean,
    /** True while the walk is running; false afterwards, whether it finished or failed. */
    val running: Boolean,
    /** The failure that stopped the walk, or null when it finished. */
    val error: String? = null
)

/**
 * What this device already has for one drive.
 *
 * The list screen reads this before it decides whether to scan: a [complete] cache is a listing of
 * the whole channel, and walking it again on every visit is exactly the wait this build removes.
 */
data class DriveCacheState(
    val chatId: Long,
    val cached: Boolean,
    /** True when the cached listing reached the end of the channel, not just its first page. */
    val complete: Boolean,
    val fileCount: Int,
    val cachedAtSeconds: Long,
    /** Files downloaded on this device that came from [chatId]. */
    val savedCount: Int,
    val scanning: Boolean,
    val scanned: Int,
)

/** One file this device has downloaded and kept, as the "saved" screen lists it. */
data class SavedFile(
    val remoteFileId: String,
    val fileName: String,
    val localPath: String,
    val sizeBytes: Long,
    val completedAtSeconds: Long,
    val chatId: Long,
)

/**
 * One group in a drive, as the file list shows it.
 *
 * [directFileCount] counts only the files whose manifest names this exact path, so a parent shows
 * its own files rather than everything beneath it - otherwise the number next to "Photos" would be
 * the total of every subfolder and would not match what opening it lists.
 *
 * [pinned] marks a group that exists only because it was created on this device. It is the one kind
 * of group with no files to describe it, and deleting it is the only way to remove it.
 */
data class GroupSnapshot(
    val chatId: Long,
    val path: String,
    val displayName: String,
    /** Zero for a top-level group; used to indent nested paths in the list. */
    val depth: Int,
    /**
     * Files directly in this group, not in the groups beneath it.
     *
     * Deliberately not recursive: a parent that read as the total of its subtree would make every
     * ancestor along a deep path show the same number. The list a selection draws *does* include
     * the subtree, so a group can read 0 here and still have rows when tapped - the alternative was
     * a branch that looked empty because its files had all been filed one level deeper.
     */
    val directFileCount: Int,
    /**
     * Files in this group *and* everything beneath it.
     *
     * The number a collapsed row should show: a folder with three subfolders of a hundred files
     * each reads as 0 directly and 300 in total, and showing only the 0 made the tree look empty -
     * which is exactly how "the folder counts are wrong" was reported. Kept beside
     * [directFileCount] rather than replacing it so a row can print both.
     */
    val totalFileCount: Int = 0,
    val pinned: Boolean = false
)

/** One step of the breadcrumb. [path] is the folder to navigate to; empty means the drive root. */
data class CrumbSnapshot(
    val path: String,
    /** Empty for the root: the shell supplies that label so it can be localized. */
    val name: String,
)

/**
 * One subfolder of the folder being listed.
 *
 * [subfolderCount] is what the desktop build draws beside the name, and [totalFileCount] is what a
 * collapsed row shows. Both are computed in [IosAppFacade.folderListing] from the path prefixes, so
 * a folder costs no query of its own.
 */
data class FolderSnapshot(
    val chatId: Long,
    val path: String,
    val name: String,
    val directFileCount: Int,
    val totalFileCount: Int,
    val subfolderCount: Int,
    /** True when this folder exists only because it was created on this device. */
    val pinned: Boolean,
)

/** One folder's contents, in the order the shell draws them: crumbs, folders, then files. */
data class FolderListingSnapshot(
    val chatId: Long,
    val path: String,
    val crumbs: List<CrumbSnapshot>,
    val folders: List<FolderSnapshot>,
    val files: List<FileSnapshot>,
    val totalFileCount: Int,
)

/**
 * One row of the trash.
 *
 * A flat shape rather than a [FileSnapshot]: what the trash screen needs is the name, when it was
 * thrown away and where it came from, and carrying the whole file row would invite the list to
 * treat a trashed file as a live one.
 */
data class TrashEntrySnapshot(
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val folderPath: String,
    val trashedAt: Long,
    val encrypted: Boolean,
    val locked: Boolean,
)

/**
 * A folder the user put in the trash.
 *
 * Separate from [TrashEntrySnapshot] because a folder is not a message: it has no id of its own and
 * nothing to open. What the screen needs is its path, when it was thrown away, and how much would
 * come back with it - the last one counted over the trashed rows beneath it.
 */
data class TrashedFolderSnapshot(
    val chatId: Long,
    val path: String,
    val name: String,
    val trashedAt: Long,
    val fileCount: Int,
    val sizeBytes: Long,
)

/**
 * What the encryption settings screen needs.
 *
 * [hasContentKey] and [keyBackupCreated] are separate answers to questions that look alike: the
 * first says whether this device can open what is already sealed, the second whether a backup
 * exists anywhere. A fresh install has neither; a device that just restored has both; a device
 * whose key file was lost has the backup but not the key.
 */
data class SettingsSnapshot(
    val encryptFiles: Boolean,
    val keyBackupCreated: Boolean,
    /** The channel chosen to hold the backup; zero means the user has not picked one yet. */
    val backupChatId: Long,
    /** Its title, or empty when the drive list has not loaded it. */
    val backupChatTitle: String,
    val hasContentKey: Boolean,
    /**
     * True when the Keychain root key was missing and had to be minted again.
     *
     * The shell writes [IosAppFacade.rootKeyBase64ToPersist] back in that case. Surfaced here too
     * so the settings screen can explain why previously stored credentials stopped working, rather
     * than leaving the user to conclude the app forgot their API hash.
     */
    val rootKeyWasRecreated: Boolean,
    /**
     * Whether the viewer may fetch the media on either side of the one on screen.
     *
     * On by default, because swiping into a photo that then takes a second to appear is why a
     * viewer feels slow. Off is legitimate too: a page of large videos costs a lot of traffic for
     * pictures nobody stopped on.
     */
    val prefetchNeighbors: Boolean = true,
) {
    /** True once a channel has been chosen; the create button stays disabled until then. */
    val hasBackupChannel: Boolean get() = backupChatId != 0L
}

/**
 * One key backup file found in a channel.
 *
 * [hint] is the plaintext reminder inside the blob, read without the passphrase; empty when the
 * blob could not be read or carried no hint. [sizeBytes] is zero in that unreadable case, which is
 * how the list tells the user a file is there but broken.
 */
data class KeyBackupEntry(
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val fileName: String,
    val sizeBytes: Long,
    val dateSeconds: Int,
    val hint: String
)

/**
 * The proxy screen's state.
 *
 * [hasPassword] and [hasSecret] are flags rather than the credentials themselves: the shell only
 * needs to render "already set", and passing a stored password back through Swift would put it in
 * a SwiftUI `@State` for no benefit. Editing a field the user leaves alone keeps the stored value.
 */
data class ProxySnapshot(
    val configured: Boolean,
    val enabled: Boolean,
    val type: String,
    val host: String,
    val port: Int,
    val username: String,
    val hasPassword: Boolean,
    val hasSecret: Boolean
)

/**
 * One route as the list shows it.
 *
 * [latencyMillis] and [error] describe the last test in this session; both null with [tested] false
 * means "never tested", which is a different answer from a test that failed, and the row draws them
 * differently. [hasPassword] rather than the password: the list never needs the secret to draw a row.
 */
data class ProxyProfileSnapshot(
    val id: String,
    val label: String,
    val type: String,
    val host: String,
    val port: Int,
    val username: String,
    val hasPassword: Boolean,
    val hasSecret: Boolean,
    val active: Boolean,
    /** Round-trip time from the last test in this session; only meaningful when [tested]. */
    val latencyMillis: Long = 0,
    val error: String? = null,
    val tested: Boolean = false,
    /** Download rate the last speed test drew through this route, in bytes per second. */
    val bytesPerSecond: Long = 0,
)

data class DownloadSnapshot(
    val remoteFileId: String,
    val transferredBytes: Long,
    val totalBytes: Long,
    val state: DownloadState,
    val localPath: String,
    /**
     * Where the file lives in the chat, so a progress row can draw the same preview the file list
     * does instead of an anonymous arrow. Zero when the caller did not know - the row then falls
     * back to an icon.
     */
    val chatId: Long = 0L,
    val messageId: Long = 0L,
) {
    //
    // Mirrors [state] for the same reason as the AuthSnapshot flags above: the Swift shell
    // reads Booleans instead of comparing class instances produced from a Kotlin enum.
    //
    val isDownloading: Boolean get() = state == DownloadState.DOWNLOADING
    val isCompleted: Boolean get() = state == DownloadState.COMPLETED
    val isFailed: Boolean get() = state == DownloadState.FAILED
    val isPaused: Boolean get() = state == DownloadState.PAUSED

    /** True while a row is worth drawing: running, paused, or stopped with a reason. */
    val isLive: Boolean get() = isDownloading || isPaused || isFailed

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

/**
 * Caches a document, recording whether its bytes are sealed.
 *
 * The flag is passed in rather than derived from the caption here because the decision belongs to
 * the facade, which owns the codec: this is a top-level function, so it can only be told.
 */
private fun RemoteDocument.toCached(encrypted: Boolean, folderPath: String) = IosDriveCache.CachedFile(
    messageId = messageId,
    remoteFileId = remoteFileId,
    fileName = fileName,
    mimeType = mimeType,
    sizeBytes = sizeBytes,
    caption = caption,
    dateSeconds = dateSeconds,
    mediaKind = mediaKind.name,
    encrypted = encrypted,
    // Passed in for the same reason as `encrypted`: this is a top-level function, so only the
    // facade - which owns the codec - can read the caption.
    folderPath = folderPath,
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
