import SwiftUI
import Shared
import AVFoundation
import UniformTypeIdentifiers
import UIKit
import PhotosUI
import Photos

@main
struct TeleDriveApp: App {
    @StateObject private var model = AppModel()

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .task { model.start() }
        }
    }
}

/// Owns the Kotlin facade and mirrors its state into SwiftUI.
///
/// The facade cannot push into `ObservableObject`; it calls `IosAppObserver` on the main run loop,
/// which is what keeps `@Published` mutations legal.
///
/// `auth` starts as `nil` rather than as a default `AuthSnapshot`, because building one would mean
/// naming a Kotlin companion object from Swift, and that spelling is not stable across Kotlin
/// releases. `nil` also means exactly the right thing on screen: nothing has been reported yet.
@MainActor
final class AppModel: ObservableObject {
    @Published var auth: AuthSnapshot?
    @Published var connection: ConnectionSnapshot?
    @Published var drives: [DriveSnapshot] = []
    @Published var downloads: [DownloadSnapshot] = []
    /// One row per transfer, so a multi-file pick shows a bar per file and only the failed one
    /// offers a retry. Replaces the single `uploadInProgress` flag, which could not say which
    /// file was moving and gave up entirely on the first failure.
    @Published var uploads: [UploadSnapshot] = []
    /// Each drive's file list, owned here rather than in the view.
    ///
    /// The list has to survive a view being torn down and re-created, and it has to be updated by
    /// the facade when an upload lands - neither is possible with state the view owns. This is
    /// also what makes the cached page appear the instant a drive is opened.
    @Published var filesByChat: [Int64: [FileSnapshot]] = [:]

    /// Groups per drive, recomputed from the files the list already holds.
    ///
    /// Derived rather than fetched: every manifest carries its `folderPath`, so the groups are a
    /// projection of [filesByChat] and cannot disagree with the rows beneath them. That also means
    /// they cost nothing to refresh after an upload or a rename - just a local reconstruction.
    @Published var groupsByChat: [Int64: [GroupSnapshot]] = [:]

    /// Next page cursor per drive, -1 meaning "no more pages".
    ///
    /// The facade reports the cursor through its own result callback, but the view cannot hold a
    /// completion handler across a rebuild, so the value is mirrored here.
    @Published var nextFromByChat: [Int64: Int64] = [:]
    /// The alert text. English engine messages are translated on the way in (see `ErrorText`), so
    /// every view can keep assigning whatever the engine reported.
    @Published var lastError: String? {
        didSet {
            guard let message = lastError else { return }
            let translated = ErrorText.chinese(message)
            if translated != message { lastError = translated }
        }
    }

    /// Bumped whenever a preview becomes available for a file that is already on screen.
    ///
    /// The rows key their thumbnail task on it: a preview made after the upload lands has nothing
    /// else to announce it - the row's identity and its local path are both unchanged - so without
    /// this an uploaded photo would sit there with an icon until the next launch.
    @Published var previewRevision = 0
    @Published var lastSavedPath: String?
    /// File names this device has just sent, per drive.
    ///
    /// The list scrolls to the top only when the new head is one of these. A plain refresh also
    /// moves the head - another device added something - and jumping the list under the user's
    /// finger in that case reads as a bug, so the two cases have to be told apart.
    ///
    /// The name is used rather than the message id because the id does not exist yet when the
    /// upload starts, and it is consumed (removed) as soon as it matches the head, so a stale
    /// entry cannot affect a later refresh.
    @Published var pendingUploadNames: [Int64: [String]] = [:]
    /// Chat ids of the user's storage drives. TDLib keeps no notion of "my storage chats",
    /// so the shell owns the list, persists it, and hands it back on refresh.
    @Published var driveIds: [Int64] = []
    /// True while any transfer is running; the picker buttons use it to stay disabled.
    ///
    /// Derived from the rows rather than tracked separately, so a transfer that fails cannot
    /// leave the flag stuck on and permanently disable the upload buttons - which is exactly what
    /// happened when this was a Bool set before the send and cleared only on success.
    var uploadInProgress: Bool { uploads.contains { $0.isUploading } }

    /// The encryption screen's state, refreshed on demand rather than pushed: the facade owns it
    /// and nothing else changes it, so a read whenever the sheet opens is cheaper and less error
    /// prone than another observer callback to thread through.
    @Published var settings: SettingsSnapshot?

    /// The proxy screen's state, read on demand for the same reason as [settings]: the facade owns
    /// the stored route and the shell only renders it.
    @Published var proxy: ProxySnapshot?

    /// The saved proxy routes, in the order the facade keeps them.
    ///
    /// Separate from [proxy] rather than replacing it: the single route still answers "is anything
    /// dialled at all" for older screens, while this list is what the proxy screen renders.
    @Published var proxies: [ProxyProfileSnapshot] = []

    /// True when an api_id/api_hash pair is already on this device.
    ///
    /// Tells "first run" apart from "a saved session that TDLib has not answered for yet": both
    /// report an uninitialized authorization state in the first seconds after launch, and showing
    /// the sign-in form for the second one is exactly what made every relaunch look like a
    /// sign-out.
    @Published var hasSavedAccount = false

    private var facade: IosAppFacade?
    /// Held so the observer outlives the call that registered it and cannot be deallocated
    /// while Kotlin still holds a reference to it.
    private var observer: Observer?
    private var driveStoreURL: URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("drives.json")
    }

    private func loadDriveIds() -> [Int64] {
        guard let url = driveStoreURL,
              let data = try? Data(contentsOf: url),
              let list = try? JSONDecoder().decode([Int64].self, from: data) else {
            return []
        }
        return list
    }

    private func saveDriveIds() {
        guard let url = driveStoreURL else { return }
        do {
            let data = try JSONEncoder().encode(driveIds)
            try data.write(to: url, options: .atomic)
        } catch {
            lastError = error.localizedDescription
        }
    }

    func start() {
        guard facade == nil else { return }
        do {
            let container = try ContainerPaths.resolve()
            let directories = IosStorageDirectories(
                documents: container.documents,
                library: container.library,
                caches: container.caches
            )

            // Must run before the facade starts. TDLib aborts the whole process when its
            // database directory is missing, instead of creating it or reporting an error.
            try ContainerPaths.createDirectories(directories.all())

            // The facade mints a key when the stored one is absent or unreadable, and reports the
            // new text back so it can be persisted here. Until that write lands, a relaunch would
            // start another session database - the same mismatch upstream deletes the old one for.
            let stored = KeychainStore.loadRootKey() ?? ""
            // Read before the facade is built, not after: these are what let an install that lost
            // its container still open the session database and replay the account.
            let storedDatabaseKey = KeychainStore.load(.databaseKey) ?? ""
            let storedApiId = Int32(KeychainStore.load(.apiId) ?? "") ?? 0
            let storedApiHash = KeychainStore.load(.apiHash) ?? ""
            let storedPhone = KeychainStore.load(.phone) ?? ""
            hasSavedAccount = storedApiId != 0 && !storedApiHash.isEmpty
            let facade = IosAppFacade(
                rootKeyBase64: stored,
                directories: directories,
                clientVersion: Bundle.main.versionString,
                tdlibDatabaseKeyBase64: storedDatabaseKey,
                storedApiId: storedApiId,
                storedApiHash: storedApiHash,
                storedPhone: storedPhone
            )
            if let replacement = facade.rootKeyBase64ToPersist {
                try KeychainStore.storeRootKey(replacement)
            }
            // Written on the first launch that has to reconstruct it, so from then on the session
            // database is readable even if the root key is later replaced.
            if let databaseKey = facade.tdlibDatabaseKeyBase64ToPersist {
                try? KeychainStore.store(databaseKey, as: .databaseKey)
            }

            let observer = Observer(model: self)
            facade.setObserver(observer: observer)
            facade.start()
            self.observer = observer
            self.facade = facade
            persistIdentity()

            // Drives exist only as ids across launches. Restoring them here is what keeps the
            // list from coming back empty after a restart.
            let restored = loadDriveIds()
            driveIds = restored
            refreshDrives()
        } catch {
            lastError = error.localizedDescription
        }
    }

    // ---- authentication -------------------------------------------------------------------

    func submitCredentials(apiId: String, apiHash: String, done: @escaping (String?) -> Void) {
        guard let id = Int32(apiId), id > 0 else {
            done("API id must be a number")
            return
        }
        facade?.submitCredentials(apiId: id, apiHash: apiHash, onResult: { message in
            // Only stored once Telegram accepted the pair: a rejected id would otherwise be replayed
            // on every launch, and the app would fail before the user could correct it.
            if message == nil { self.persistIdentity() }
            done(message)
        })
    }

    func submitPhone(_ phone: String, done: @escaping (String?) -> Void) {
        facade?.submitPhoneNumber(phoneNumber: phone, onResult: { message in
            // Kept even on failure: a rejected number is exactly when another one gets typed.
            self.persistIdentity()
            done(message)
        })
    }

    func submitCode(_ code: String, done: @escaping (String?) -> Void) {
        facade?.submitCode(code: code, onResult: done)
    }

    func submitPassword(_ password: String, done: @escaping (String?) -> Void) {
        facade?.submitPassword(password: password, onResult: { [weak self] message in
            // Stored only once Telegram accepted it, so a typo never becomes the saved password.
            if message == nil, let accepted = self?.facade?.passwordToPersist {
                try? KeychainStore.store(accepted, as: .password)
            }
            self?.facade?.clearPendingPassword()
            done(message)
        })
    }

    func submitEmail(_ email: String, done: @escaping (String?) -> Void) {
        facade?.submitEmailAddress(email: email, onResult: done)
    }

    func submitEmailCode(_ code: String, done: @escaping (String?) -> Void) {
        facade?.submitEmailCode(code: code, onResult: done)
    }

    func restart() {
        facade?.restartAuthentication(onResult: { _ in })
    }

    /// Restarts the handshake and reports back, so the button can say what happened.
    ///
    /// The old version returned immediately and dropped the answer, which is why "返回上一步" looked
    /// broken: the view it sits in is replaced by whatever state Telegram reports next, and when that
    /// state did not change there was no feedback at all.
    func restart(done: @escaping (String?) -> Void) {
        facade?.restartAuthentication(onResult: done)
    }

    /// Writes whatever the facade minted or accepted into the Keychain.
    ///
    /// Nothing here goes to `UserDefaults`: that store is not encrypted, is not restored with the
    /// account, and is not where a secret of any kind belongs. The pair and the number are plain
    /// text on the Kotlin side for exactly as long as this call takes.
    private func persistIdentity() {
        guard let active = facade else { return }
        if let pair = active.credentialsToPersist {
            let parts = pair.split(separator: "\n", omittingEmptySubsequences: false)
            if parts.count >= 2 {
                try? KeychainStore.store(String(parts[0]), as: .apiId)
                try? KeychainStore.store(String(parts[1]), as: .apiHash)
                hasSavedAccount = true
            }
        }
        if let phone = active.phoneToPersist {
            try? KeychainStore.store(phone, as: .phone)
        }
    }

    /// The number the sign-in form starts with, empty on a device that never signed in.
    var rememberedPhone: String { facade?.rememberedPhone ?? "" }

    /// Where each secret currently lives, for the settings screen - see `KeychainStore.describe`.
    var identityReport: String { KeychainStore.describe() }

    func resendCode() {
        facade?.resendCode(onResult: { _ in })
    }

    /// Asks Telegram to send another code and passes its answer to the caller.
    func resendCode(done: @escaping (String?) -> Void) {
        facade?.resendCode(onResult: done)
    }

    // ---- drives and files -----------------------------------------------------------------

    func refreshDrives() {
        // Restores the previously discovered drives from disk before touching the network, so the
        // list is on screen immediately instead of after a full account scan. The scan still runs;
        // it only recomputes counts whose cache has aged out.
        let cached = facade?.cachedDrives() ?? []
        if !cached.isEmpty && drives.isEmpty {
            drives = cached
        }
        // Passes the remembered ids as a hint and still searches, so a drive created on another
        // platform shows up even though this install has never seen its chat id.
        // Kotlin's List<Long> bridges as [KotlinLong]; [Int64] is not accepted implicitly.
        let chatIds: [KotlinLong] = driveIds.map { KotlinLong(value: $0) }
        facade?.refreshDrivesCached(chatIds: chatIds, forceRecount: false, onResult: { [weak self] message in
            if let message { self?.lastError = message }
        })
    }

    /// Pull-to-refresh: recounts every drive, which is the only way a stale count gets corrected
    /// without reopening the app.
    func recountDrives() {
        let chatIds: [KotlinLong] = driveIds.map { KotlinLong(value: $0) }
        facade?.refreshDrivesCached(chatIds: chatIds, forceRecount: true, onResult: { [weak self] message in
            if let message { self?.lastError = message }
        })
    }

    /// Recounts one drive after its contents changed.
    ///
    /// The bulk refresh deliberately skips drives whose count is still fresh, which is what makes
    /// a cold start cheap. An upload or a delete makes that stored number wrong while it is still
    /// well inside the freshness window, so the affected drive is asked for by name instead of
    /// waiting out the expiry.
    func recountDrive(_ chatId: Int64) {
        facade?.refreshDrivesCached(chatIds: [KotlinLong(value: chatId)],
                                    forceRecount: true,
                                    onResult: { [weak self] message in
            if let message { self?.lastError = message }
        })
    }

    /// Keeps the stored ids in step with what discovery actually found.
    ///
    /// The id list is only an accelerator: discovery searches Telegram and works without it, so
    /// this records the result rather than gating it.
    func rememberDrives(_ ids: [Int64]) {
        guard ids != driveIds else { return }
        driveIds = ids
        saveDriveIds()
    }

    /// Opens a drive's file list.
    ///
    /// The result arrives through [onFilesChanged] rather than a completion handler, because the
    /// list is now owned by the model: the facade inserts an uploaded file into it directly, and a
    /// view-owned array could not be updated that way. `fromMessageId` 0 means "first page", which
    /// is served from the cache before the network is asked anything.
    func loadFiles(chatId: Int64, fromMessageId: Int64, done: (() -> Void)? = nil) {
        facade?.listFiles(chatId: chatId, fromMessageId: fromMessageId, limit: 50, onResult: { [weak self] page, message in
            guard let self else { done?(); return }
            if let message {
                self.lastError = message
            } else {
                // 0 means "nothing below this page"; the list uses it to stop asking.
                self.nextFromByChat[chatId] = page?.nextFromMessageId ?? 0
            }
            done?()
        })
    }

    /// The cursor the list should pass to its next page request, 0 when there is nothing left.
    func nextFrom(for chatId: Int64) -> Int64 {
        nextFromByChat[chatId] ?? 0
    }

    /// The list already known for [chatId], for a view that has just appeared.
    func files(for chatId: Int64) -> [FileSnapshot] {
        filesByChat[chatId] ?? []
    }

    /// Groups for one drive. Empty until the first page has arrived, which is correct: the groups
    /// are read out of the files, so there is nothing to show before there are files to read.
    func groups(for chatId: Int64) -> [GroupSnapshot] {
        groupsByChat[chatId] ?? []
    }

    // MARK: - Full drive index

    /// Files the walking index has found for each drive so far.
    ///
    /// Published separately from `filesByChat` because it answers a different question: the list
    /// says what is on screen, this says how much of the drive has been read. Polled from Kotlin
    /// rather than pushed, because a scan reports once per page and every push would cross the
    /// Swift/Kotlin boundary to redraw one number.
    @Published var indexScanned: [Int64: Int32] = [:]

    /// Drives whose index is being built right now.
    @Published var indexingChats: Set<Int64> = []

    private var indexTimers: [Int64: Timer] = [:]

    /// Walks a drive once, but only when this device does not already hold the whole listing.
    ///
    /// Opening a drive used to start a full channel walk every single time, which is why a large
    /// drive re-read from the top on every visit. The cached listing is the whole channel as of the
    /// last scan, and anything added since arrives through the live message updates the facade
    /// keeps; a user who wants to distrust that has [rescanIndex], which is the only path that
    /// forces the walk.
    func startIndex(_ chatId: Int64) {
        guard let facade, !indexingChats.contains(chatId) else { return }
        let state = facade.cacheState(chatId: chatId)
        cacheStates[chatId] = state
        if state.complete && !state.scanning {
            // Complete cache: the paging cursor must read "exhausted", or the list would ask for a
            // page it is already showing.
            nextFromByChat[chatId] = 0
            return
        }
        beginIndex(chatId)
    }

    /// The explicit "re-read this channel" action, which walks even a complete cache.
    func rescanIndex(_ chatId: Int64) {
        guard let facade else { return }
        indexingChats.insert(chatId)
        indexScanned[chatId] = 0
        facade.rescanDrive(chatId: chatId) { [weak self] message in
            self?.finishIndex(chatId, error: message)
        }
        pollIndex(chatId)
    }

    private func beginIndex(_ chatId: Int64) {
        guard let facade else { return }
        indexingChats.insert(chatId)
        indexScanned[chatId] = 0
        facade.indexDrive(chatId: chatId, onResult: { [weak self] message in
            self?.finishIndex(chatId, error: message)
        })
        pollIndex(chatId)
    }

    /// Polled on the main run loop: the facade publishes progress through a value the shell reads,
    /// and a quarter second is fast enough to look live without competing with the list's redraws.
    private func pollIndex(_ chatId: Int64) {
        indexTimers[chatId]?.invalidate()
        indexTimers[chatId] = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) {
            [weak self] _ in
            guard let self, let facade = self.facade else { return }
            guard let scan = facade.currentIndexScan(chatId: chatId) else { return }
            self.indexScanned[chatId] = scan.scanned
            if !scan.running {
                self.finishIndex(chatId, error: scan.error)
            }
        }
    }

    private func finishIndex(_ chatId: Int64, error: String?) {
        indexTimers[chatId]?.invalidate()
        indexTimers[chatId] = nil
        indexingChats.remove(chatId)
        reloadCacheState(chatId)
        if error == nil {
            // The walk published the whole channel, so the paging cursor has to read "exhausted".
            // Left at the last page's cursor, the list would ask for one more page and append rows
            // it is already showing.
            nextFromByChat[chatId] = 0
        }
        if let error, !error.isEmpty {
            lastError = error
        }
    }

    /// How many files the walk has found, or nil when it has never run for this drive.
    func indexProgress(_ chatId: Int64) -> Int32? {
        indexScanned[chatId]
    }

    func isIndexing(_ chatId: Int64) -> Bool {
        indexingChats.contains(chatId)
    }

    // MARK: - caches, saved files, upload history

    /// What this device already holds for each drive, as the facade reports it.
    @Published var cacheStates: [Int64: DriveCacheState] = [:]

    /// Files downloaded on this device, newest first.
    @Published var savedFiles: [SavedFile] = []

    /// Uploads that already finished, including failures from earlier launches.
    @Published var uploadRecords: [UploadRecord] = []

    func cacheState(_ chatId: Int64) -> DriveCacheState? {
        cacheStates[chatId]
    }

    /// Re-reads one drive's cache state, and corrects the paging cursor when it comes back complete.
    func reloadCacheState(_ chatId: Int64) {
        guard let facade else { return }
        let state = facade.cacheState(chatId: chatId)
        cacheStates[chatId] = state
        if state.complete && !state.scanning {
            nextFromByChat[chatId] = 0
        }
    }

    /// The cheap refresh: one search of the newest page, merged into what is on screen.
    func refreshHead(_ chatId: Int64, done: (() -> Void)? = nil) {
        facade?.refreshHead(chatId: chatId) { [weak self] message in
            guard let self else { done?(); return }
            if let message { self.lastError = message }
            self.reloadCacheState(chatId)
            done?()
        }
    }

    func reloadSaved() {
        savedFiles = facade?.savedFiles() ?? []
    }

    func deleteSaved(_ file: SavedFile, done: @escaping (String?) -> Void) {
        // A missing facade is answered rather than swallowed: a caller waiting on this closure is
        // usually holding a spinner up, and a callback that never runs looks like a hung app.
        guard let facade else {
            done("应用还没准备好，请稍后重试。")
            return
        }
        facade.deleteSavedFile(remoteFileId: file.remoteFileId) { [weak self] message in
            self?.reloadSaved()
            done(message)
        }
    }

    func clearSaved(done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还没准备好，请稍后重试。")
            return
        }
        facade.clearSavedFiles { [weak self] message in
            self?.reloadSaved()
            done(message)
        }
    }

    func reloadUploadHistory() {
        uploadRecords = facade?.uploadHistory() ?? []
    }

    func retryRecorded(_ record: UploadRecord, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还没准备好，请稍后重试。")
            return
        }
        facade.retryRecordedUpload(localId: record.localId) { [weak self] message in
            self?.reloadUploadHistory()
            done(message)
        }
    }

    func dismissRecord(_ record: UploadRecord) {
        facade?.dismissUploadRecord(localId: record.localId)
        reloadUploadHistory()
    }

    func clearUploadHistory(done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还没准备好，请稍后重试。")
            return
        }
        facade.clearUploadHistory { [weak self] message in
            self?.reloadUploadHistory()
            done(message)
        }
    }

    /// Forgets every cached listing. Saved files stay: this is about what the channel holds.
    func clearCachedListings(done: @escaping () -> Void) {
        guard let facade else {
            done()
            return
        }
        facade.clearCachedListings { [weak self] _ in
            guard let self else { done(); return }
            self.cacheStates = [:]
            self.nextFromByChat = [:]
            self.reloadSaved()
            done()
        }
    }

    /// Telegram's own preview for a file. Returns nil for anything without one.
    ///
    /// Kotlin hands back base64 text, not bytes: a `KotlinByteArray` cannot be read from Swift
    /// without a subscript spelling that only fails at build time.
    /// A preview for one row, cheapest answer first.
    ///
    /// The copy on this device comes first: for a sealed file it is the only plaintext on the
    /// phone, and after a download it is already decoded, so the row updates the moment the
    /// download finishes instead of waiting for Telegram to produce a preview of a container it
    /// cannot read. Then the thumbnail this app made for the file, which is what gives an upload a
    /// preview before anyone downloads it. TDLib's own preview is the last answer, and it is the
    /// right one for a file uploaded from another device.
    func thumbnail(for file: FileSnapshot, done: @escaping (Data?) -> Void) {
        // `localPath` is optional on the Kotlin side: null means "never downloaded here".
        let isVideo = file.mimeType.lowercased().hasPrefix("video/")
        if let path = file.localPath, !path.isEmpty, FileManager.default.fileExists(atPath: path) {
            if isVideo {
                // A video's preview is its own first frame: the copy is on this device, so there is
                // nothing to ask for and nothing to wait for - and for a sealed file it is the only
                // depictable thing that exists here at all.
                Task {
                    if let data = await Self.videoFrameData(path: path) {
                        done(data)
                    } else {
                        requestThumbnail(for: file, done: done)
                    }
                }
                return
            }
            if let data = Self.previewData(path: path) {
                done(data)
                return
            }
        }
        requestThumbnail(for: file, done: done)
    }

    /// Asks the facade, which answers from its own stored copy or from Telegram.
    ///
    /// A failure is retried once after a short pause: the first ask can lose a race with the
    /// connection coming up after a launch, and the tile has no other reason to ask again.
    private func requestThumbnail(for file: FileSnapshot, done: @escaping (Data?) -> Void) {
        facade?.loadThumbnail(chatId: file.chatId, messageId: file.messageId) { [weak self] encoded, _ in
            guard let encoded, let data = Data(base64Encoded: encoded), !data.isEmpty else {
                Task {
                    try? await Task.sleep(nanoseconds: 700_000_000)
                    self?.facade?.loadThumbnail(chatId: file.chatId, messageId: file.messageId) { second, _ in
                        if let second, let data = Data(base64Encoded: second), !data.isEmpty {
                            done(data)
                        } else {
                            done(nil)
                        }
                    }
                }
                return
            }
            done(data)
        }
    }

    /// Keeps a preview for the file that was just uploaded.
    ///
    /// Called when an upload lands: the source file is still on this device, so the row can show
    /// what it looks like without the file being downloaded back, and without Telegram having to
    /// generate a preview for it - which it will not do for a container.
    func rememberPreview(localId: String, sourcePath: String) {
        guard let upload = uploads.first(where: { $0.localId == localId }),
              !upload.remoteFileId.isEmpty else {
            return
        }
        let isVideo = upload.fileName.lowercased().hasSuffix(".mov")
            || upload.fileName.lowercased().hasSuffix(".mp4")
            || upload.fileName.lowercased().hasSuffix(".m4v")
        if isVideo {
            Task {
                guard let data = await Self.videoFrameData(path: sourcePath) else { return }
                facade?.storeThumbnail(remoteFileId: upload.remoteFileId, data: data.kotlinByteArray())
                previewRevision &+= 1
            }
            return
        }
        guard let data = Self.previewData(path: sourcePath) else { return }
        facade?.storeThumbnail(remoteFileId: upload.remoteFileId, data: data.kotlinByteArray())
        previewRevision &+= 1
    }

    /// Downscales an image on disk into a small JPEG, or nil when the file is not an image.
    ///
    /// Video frames are not attempted here: an uploaded video shows its own icon until Telegram
    /// produces a preview, which is better than a black first frame that reads as a broken file.
    static func previewData(path: String, maxSide: CGFloat = 400) -> Data? {
        guard let image = UIImage(contentsOfFile: path), image.size.width > 0, image.size.height > 0 else {
            return nil
        }
        let longest = max(image.size.width, image.size.height)
        let scale = longest > maxSide ? maxSide / longest : 1
        let size = CGSize(width: (image.size.width * scale).rounded(),
                          height: (image.size.height * scale).rounded())
        let renderer = UIGraphicsImageRenderer(size: size)
        let small = renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: size))
        }
        return small.jpegData(compressionQuality: 0.8)
    }

    /// The first frame of a video on disk, as a small JPEG.
    ///
    /// Taken a tenth of a second in rather than at zero: phone videos usually open on a black or
    /// fading frame, and a black square reads as a broken file rather than as a video.
    static func videoFrameData(path: String, maxSide: CGFloat = 400) async -> Data? {
        let asset = AVURLAsset(url: URL(fileURLWithPath: path))
        let generator = AVAssetImageGenerator(asset: asset)
        // Rotation lives in the track, so without this a portrait clip comes out sideways.
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: maxSide, height: maxSide)
        let moment = CMTime(seconds: 0.1, preferredTimescale: 600)
        guard let frame = try? await generator.image(at: moment).image else { return nil }
        return UIImage(cgImage: frame).jpegData(compressionQuality: 0.8)
    }

    /// Deletes files from a drive. The caller has already confirmed; this does not ask again.
    func deleteFiles(_ files: [FileSnapshot], chatId: Int64, done: @escaping (String?) -> Void) {
        let ids: [KotlinLong] = files.map { KotlinLong(value: $0.messageId) }
        facade?.deleteFiles(chatId: chatId, messageIds: ids, onResult: done)
    }

    /// Retries a failed transfer without asking the user to pick the file again.
    func retryUpload(_ upload: UploadSnapshot) {
        // Re-armed here as well: a retry that succeeds should scroll the list exactly like a
        // first attempt, and the earlier marker was consumed (or never consumed) already.
        noteUploadStarted(chatId: upload.chatId, fileName: upload.fileName)
        facade?.retryUpload(localId: upload.localId, onResult: { [weak self] message in
            if let message { self?.lastError = message }
        })
    }

    /// Records that this device started sending [fileName] into [chatId].
    ///
    /// The message id is not known yet - Telegram assigns it - so the name is what the list can
    /// match against once the new row actually arrives.
    func noteUploadStarted(chatId: Int64, fileName: String) {
        var names = pendingUploadNames[chatId] ?? []
        names.append(fileName)
        // Bounded on purpose. A marker whose file never becomes the head (another device posted
        // in between) would otherwise sit here forever and could scroll the list for an unrelated
        // row much later.
        if names.count > 8 { names.removeFirst(names.count - 8) }
        pendingUploadNames[chatId] = names
    }

    /// True when [fileName] was uploaded by this device and has not been scrolled to yet.
    ///
    /// Consumes the marker, so one upload causes at most one scroll.
    func consumeUploadMarker(chatId: Int64, fileName: String) -> Bool {
        guard var names = pendingUploadNames[chatId],
              let index = names.firstIndex(of: fileName) else { return false }
        names.remove(at: index)
        pendingUploadNames[chatId] = names
        return true
    }

    func dismissUpload(_ upload: UploadSnapshot) {
        facade?.dismissUpload(localId: upload.localId)
    }

    func createDrive(_ label: String, done: @escaping (String?) -> Void) {
        facade?.createDrive(label: label, onResult: { [weak self] drive, message in
            if let drive {
                self?.driveIds.append(drive.chatId)
                self?.saveDriveIds()
            }
            done(message)
        })
    }

    /// Renames a drive. The facade republishes the list, so the row updates without a refresh.
    func renameDrive(_ chatId: Int64, to label: String, done: @escaping (String?) -> Void) {
        facade?.renameDrive(chatId: chatId, label: label, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            done(message)
        })
    }

    func deleteDrive(_ chatId: Int64, done: @escaping (String?) -> Void) {
        facade?.deleteDrive(chatId: chatId, onResult: { [weak self] message in
            if message == nil {
                self?.driveIds.removeAll { $0 == chatId }
                self?.saveDriveIds()
            }
            done(message)
        })
    }

    /// Uploads one local file into a drive. The file must already be readable in this
    /// process (the file importer hands over a security-scoped URL; copy it into tmp first).
    ///
    /// The MIME type is worked out here rather than in Kotlin: only this side sees the UTType,
    /// and Telegram stores photos, videos and documents in separate buckets. Sending a picture as
    /// `application/octet-stream` is what made it arrive as an attachment with no preview.
    func upload(_ sourceURL: URL, to drive: DriveSnapshot, folderPath: String = "", done: @escaping (String?) -> Void) {
        let mime = UTType(filenameExtension: sourceURL.pathExtension)?.preferredMIMEType
            ?? "application/octet-stream"
        copyAndUpload(sourceURL: sourceURL,
                      fileName: sourceURL.lastPathComponent,
                      mimeType: mime,
                      to: drive,
                      folderPath: folderPath,
                      done: done)
    }

    /// Decodes just enough to tell Telegram the pixel size and video length. Zero means unknown;
    /// Telegram accepts that and fills it in server-side.
    private static func measure(url: URL,
                                data: Data,
                                isVideo: Bool) async -> (width: Int32, height: Int32, duration: Int32) {
        if isVideo {
            let asset = AVURLAsset(url: url)
            var width: Int32 = 0
            var height: Int32 = 0
            var duration: Int32 = 0
            if let track = try? await asset.loadTracks(withMediaType: .video).first {
                if let natural = try? await track.load(.naturalSize) {
                    width = Int32(natural.width)
                    height = Int32(natural.height)
                }
            }
            if let length = try? await asset.load(.duration) {
                let seconds = CMTimeGetSeconds(length)
                if seconds.isFinite && seconds > 0 { duration = Int32(seconds.rounded()) }
            }
            return (width, height, duration)
        }
        if let image = UIImage(data: data) {
            return (Int32(image.size.width), Int32(image.size.height), 0)
        }
        return (0, 0, 0)
    }

    /// When the picked asset was taken, from the photo library.
    ///
    /// `loadTransferable` hands over bytes with no metadata, and the temporary file this app writes
    /// for them was created a second ago, so the gallery would file every library upload under
    /// "today". The picker item still carries its library identifier, whose asset has the
    /// creation date the Photos app sorts by. Reading it uses the photo library access the
    /// Info.plist already declares; a refused or unknown identifier returns nil and the upload
    /// keeps the file's own dates, the same fallback a file from Files gets.
    private static func takenDate(of item: PhotosPickerItem) async -> Date? {
        guard let identifier = item.itemIdentifier else { return nil }
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard status == .authorized || status == .limited else { return nil }
        let fetch = PHAsset.fetchAssets(withLocalIdentifiers: [identifier], options: nil)
        return fetch.firstObject?.creationDate
    }

    private func copyAndUpload(sourceURL: URL,
                               fileName: String,
                               mimeType: String,
                               to drive: DriveSnapshot,
                               folderPath: String,
                               done: @escaping (String?) -> Void) {
        let copyURL = FileManager.default.temporaryDirectory
            .appendingPathComponent(fileName)
        do {
            try? FileManager.default.removeItem(at: copyURL)
            try FileManager.default.copyItem(at: sourceURL, to: copyURL)
        } catch {
            done(error.localizedDescription)
            return
        }
        // Measured from the copy that is actually being sent: Telegram uses these numbers to size
        // the preview box, and a video that claims no dimensions arrives as a stub.
        let isVideo = mimeType.hasPrefix("video/")
        Task { @MainActor in
            let size = await Self.measure(url: copyURL, data: Data(), isVideo: isVideo)
            sendUpload(localPath: copyURL.path,
                       fileName: fileName,
                       mimeType: mimeType,
                       width: size.width,
                       height: size.height,
                       duration: size.duration,
                       to: drive,
                       folderPath: folderPath,
                       done: done)
        }
    }

    // MARK: - Groups

    /// Rebuilds one drive's groups from the files already in memory.
    ///
    /// Cheap by design - no network, no disk beyond one small file - so it can run on every
    /// files-changed notification without the list stuttering.
    func refreshGroups(chatId: Int64) {
        groupsByChat[chatId] = facade?.groups(chatId: chatId) ?? []
    }

    func createGroup(chatId: Int64, path: String, done: @escaping (String?) -> Void) {
        facade?.createGroup(chatId: chatId, path: path, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.refreshGroups(chatId: chatId)
            done(message)
        })
    }

    func renameGroup(chatId: Int64, path: String, name: String, done: @escaping (String?) -> Void) {
        facade?.renameGroup(chatId: chatId, path: path, name: name, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.refreshGroups(chatId: chatId)
            done(message)
        })
    }

    func deleteGroup(chatId: Int64, path: String, done: @escaping (String?) -> Void) {
        facade?.deleteGroup(chatId: chatId, path: path, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.refreshGroups(chatId: chatId)
            done(message)
        })
    }

    // MARK: - Folder browsing, trash and the gallery

    /// One folder's contents, straight from the facade.
    ///
    /// Not cached in a `@Published` dictionary like [groupsByChat]: the answer depends on which
    /// folder is open, so caching it here would mean invalidating it on every push and every
    /// navigation, and the facade already keeps the rows it builds this from.
    func folderListing(chatId: Int64, path: String, sort: String, ascending: Bool) -> FolderListingSnapshot {
        guard let facade else {
            return FolderListingSnapshot(
                chatId: chatId,
                path: path,
                crumbs: [],
                folders: [],
                files: [],
                totalFileCount: 0
            )
        }
        return facade.folderListing(chatId: chatId, path: path, sort: sort, ascending: ascending)
    }

    func trashEntries(chatId: Int64) -> [TrashEntrySnapshot] {
        facade?.trashEntries(chatId: chatId) ?? []
    }

    func galleryFiles(chatId: Int64, tab: String) -> [FileSnapshot] {
        facade?.galleryFiles(chatId: chatId, tab: tab) ?? []
    }

    func moveToTrash(chatId: Int64, messageIds: [Int64], done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        // Kotlin's `List<Long>` arrives as `[KotlinLong]`, so the ids are boxed here rather than
        // leaking that detail into the views.
        let ids = messageIds.map { KotlinLong(value: $0) }
        facade.moveToTrash(chatId: chatId, messageIds: ids, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            done(message)
        })
    }

    func trashFolder(chatId: Int64, path: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.trashFolder(chatId: chatId, path: path, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.refreshGroups(chatId: chatId)
            done(message)
        })
    }

    func restoreFromTrash(chatId: Int64, messageIds: [Int64], done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        let ids = messageIds.map { KotlinLong(value: $0) }
        facade.restoreFromTrash(chatId: chatId, messageIds: ids, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            done(message)
        })
    }

    func deleteFromTrash(chatId: Int64, messageIds: [Int64], done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        let ids = messageIds.map { KotlinLong(value: $0) }
        facade.deleteFromTrash(chatId: chatId, messageIds: ids, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSaved()
            done(message)
        })
    }

    func emptyTrash(chatId: Int64, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.emptyTrash(chatId: chatId, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSaved()
            done(message)
        })
    }

    func clearExpiredTrash(chatId: Int64, retentionDays: Int32, done: @escaping (String?) -> Void) {
        guard let facade else {
            done(nil)
            return
        }
        facade.clearExpiredTrash(chatId: chatId, retentionDays: retentionDays, onResult: { message in
            done(message)
        })
    }

    // ------------------------------------------------------------ folders and placement

    func folderPaths(chatId: Int64) -> [String] {
        facade?.folderPaths(chatId: chatId) ?? []
    }

    func trashedFolders(chatId: Int64) -> [TrashedFolderSnapshot] {
        facade?.trashFolders(chatId: chatId) ?? []
    }

    func restoreFolder(chatId: Int64, path: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.restoreFolder(chatId: chatId, path: path, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.refreshGroups(chatId: chatId)
            done(message)
        })
    }

    func deleteFolderForever(chatId: Int64, path: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.deleteFolderForever(chatId: chatId, path: path, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.refreshGroups(chatId: chatId)
            self?.reloadSaved()
            done(message)
        })
    }

    func renameFile(
        chatId: Int64,
        messageId: Int64,
        name: String,
        done: @escaping (String?) -> Void
    ) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.renameFile(
            chatId: chatId,
            messageId: messageId,
            name: name,
            onResult: { [weak self] message in
                if let message { self?.lastError = message }
                done(message)
            }
        )
    }

    func moveFiles(
        chatId: Int64,
        messageIds: [Int64],
        to path: String,
        done: @escaping (String?) -> Void
    ) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        let ids = messageIds.map { KotlinLong(value: $0) }
        facade.moveFiles(
            chatId: chatId,
            messageIds: ids,
            destinationPath: path,
            onResult: { [weak self] message in
                if let message { self?.lastError = message }
                self?.refreshGroups(chatId: chatId)
                done(message)
            }
        )
    }

    func renameFolder(chatId: Int64, path: String, name: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.renameFolder(
            chatId: chatId,
            path: path,
            name: name,
            onResult: { [weak self] message in
                if let message { self?.lastError = message }
                self?.refreshGroups(chatId: chatId)
                done(message)
            }
        )
    }

    func moveFolder(chatId: Int64, path: String, to destination: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("TeleDrive is still starting up.")
            return
        }
        facade.moveFolder(
            chatId: chatId,
            path: path,
            destinationPath: destination,
            onResult: { [weak self] message in
                if let message { self?.lastError = message }
                self?.refreshGroups(chatId: chatId)
                done(message)
            }
        )
    }

    /// Single upload path. Both entry points end here, so the progress row, the error surface and
    /// the post-upload insertion cannot drift apart between them.
    ///
    /// Nothing reloads after a successful send. The facade inserts the new file into
    /// [filesByChat] and pushes it through [onFilesChanged], which is what makes it appear without
    /// a relaunch; refetching the first page here instead would be both slower and, before the
    /// cache existed, the reason the file seemed missing until the app was reopened.
    private func sendUpload(localPath: String,
                            fileName: String,
                            mimeType: String,
                            width: Int32,
                            height: Int32,
                            duration: Int32,
                            to drive: DriveSnapshot,
                            folderPath: String,
                            takenDate: Date? = nil,
                            done: @escaping (String?) -> Void) {
        // Unique per transfer, not per file: sending the same asset twice is legitimate and the
        // two rows must stay distinguishable while both are in flight.
        let localId = UUID().uuidString
        // Set before the send starts, not after it returns: the marker is what tells the list,
        // once the new row appears, that it should scroll to it.
        noteUploadStarted(chatId: drive.chatId, fileName: fileName)
        // The gallery buckets by the date the picture was taken (what the Android build stores in
        // the manifest's `ct`), so the upload has to carry that date instead of the upload time.
        // A picture picked from the album has no usable date on disk - the bytes sit in a
        // temporary file written a moment ago - so its date comes from the library asset
        // ([takenDate]). Files imported from the Files app keep their original creation date;
        // anything else falls back to the modification date the same way the desktop build does.
        let attributes = try? FileManager.default.attributesOfItem(atPath: localPath)
        let createdDate = takenDate
            ?? (attributes?[.creationDate] as? Date)
            ?? (attributes?[.modificationDate] as? Date)
        let createdSeconds = Int32(createdDate?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)
        facade?.uploadFile(
            localId: localId,
            localPath: localPath,
            fileName: fileName,
            mimeType: mimeType,
            width: width,
            height: height,
            durationSeconds: duration,
            chatId: drive.chatId,
            folderPath: folderPath,
            createdAtSeconds: createdSeconds,
            onResult: { [weak self] message in
                if let message {
                    self?.lastError = message
                } else {
                    // The count beside the drive name is now one too low. Only this drive is asked
                    // for: `refreshDrives()` would rescan the whole account on every upload.
                    self?.recountDrive(drive.chatId)
                    // The source is still here, so the row gets a preview now rather than after a
                    // download nobody wants to do twice.
                    self?.rememberPreview(localId: localId, sourcePath: localPath)
                }
                done(message)
            }
        )
    }

    /// Uploads an item picked from the photo library.
    ///
    /// Photos and videos live in the library and are not files on disk, which is why a
    /// `fileImporter` cannot see them at all - it opens the Files browser and nothing else. The
    /// picker hands over the bytes instead, and the item's own UTType decides the media kind.
    ///
    /// Kept alongside the Files importer rather than instead of it: they answer different
    /// questions. "Send the video I just shot" starts in the album; "send this PDF I was given"
    /// starts in Files, and a picker that offers only one of them makes the other impossible.
    func upload(picked item: PhotosPickerItem, to drive: DriveSnapshot, folderPath: String = "", done: @escaping (String?) -> Void) {
        Task { @MainActor in
            do {
                guard let data = try await item.loadTransferable(type: Data.self) else {
                    done("无法读取所选的照片或视频。")
                    return
                }
                let type = item.supportedContentTypes.first
                let isVideo = type?.conforms(to: .movie) ?? false
                var ext = type?.preferredFilenameExtension ?? (isVideo ? "mov" : "jpg")
                var mime = type?.preferredMIMEType ?? (isVideo ? "video/quicktime" : "image/jpeg")
                var payload = data

                // iPhones capture HEIC by default, and Telegram's photo pipeline only takes JPEG:
                // a HEIC sent as `inputMessagePhoto` is rejected or silently demoted, so the user
                // sees an upload that never lands. Re-encode any non-JPEG still image to JPEG here,
                // where UIKit can decode it, and let the bytes drive the name and MIME type.
                if !isVideo && mime != "image/jpeg" {
                    if let image = UIImage(data: data),
                       let jpeg = image.jpegData(compressionQuality: 0.92) {
                        payload = jpeg
                        ext = "jpg"
                        mime = "image/jpeg"
                    }
                }

                // A stable, descriptive name: Telegram shows the file name in the drive list, and
                // a UUID would tell the user nothing.
                let stamp = Int(Date().timeIntervalSince1970)
                let name = (isVideo ? "VID" : "IMG") + "_\(stamp)." + ext
                let url = FileManager.default.temporaryDirectory.appendingPathComponent(name)
                try payload.write(to: url)

                let size = await Self.measure(url: url, data: payload, isVideo: isVideo)
                // Read after the bytes are prepared: the lookup can wait on the photo library
                // grant prompt, and nothing needs the date before the send starts.
                let takenDate = await Self.takenDate(of: item)
                sendUpload(localPath: url.path,
                           fileName: name,
                           mimeType: mime,
                           width: size.width,
                           height: size.height,
                           duration: size.duration,
                           to: drive,
                           folderPath: folderPath,
                           takenDate: takenDate,
                           done: done)
            } catch {
                done(error.localizedDescription)
            }
        }
    }

    func download(_ file: FileSnapshot) {
        facade?.downloadFile(
            remoteFileId: file.remoteFileId,
            chatId: file.chatId,
            messageId: file.messageId,
            onResult: { [weak self] path, message in
                if let message {
                    // A transfer already running for the same file is not a failure: the second
                    // request came from another page or from a warm-up, and the one in flight is
                    // the right one.
                    if message != "already downloading" {
                        self?.lastError = message
                    }
                } else if let path {
                    self?.lastError = nil
                    self?.lastSavedPath = path
                }
            }
        )
    }

    func cancel(_ file: FileSnapshot) {
        facade?.cancelDownload(remoteFileId: file.remoteFileId)
    }

    /// Stops a transfer without throwing away what already arrived.
    func pauseDownload(remoteId: String) {
        facade?.pauseDownload(remoteFileId: remoteId)
    }

    /// Picks a paused transfer back up.
    ///
    /// The row carries the chat and message ids precisely so this can run from the download list,
    /// where there is no file row to hand in: TDLib resumes from the prefix it kept, so this is a
    /// continuation rather than a second download of the same bytes.
    func resumeDownload(_ download: DownloadSnapshot) {
        facade?.downloadFile(
            remoteFileId: download.remoteFileId,
            chatId: download.chatId,
            messageId: download.messageId,
            onResult: { [weak self] path, message in
                if let message {
                    self?.lastError = message
                } else if let path {
                    self?.lastError = nil
                    self?.lastSavedPath = path
                }
            }
        )
    }

    /// Cancels by id, for the progress row, which has no file row to point at.
    func cancelDownload(remoteId: String) {
        facade?.cancelDownload(remoteFileId: remoteId)
    }

    /// A path the viewer can open for [file], decrypting a sealed copy on disk when needed.
    ///
    /// `(nil, nil)` means "not on this device": the caller should start a download. An error means
    /// the bytes are here but unreadable - a missing content key, most often - and is shown to the
    /// user instead of silently starting a download that would fail the same way.
    func prepareView(_ file: FileSnapshot, done: @escaping (String?, String?) -> Void) {
        guard let facade else {
            done(nil, "会话还没有准备好")
            return
        }
        facade.prepareView(remoteFileId: file.remoteFileId, onResult: { path, message in
            done(path, message)
        })
    }

    /// Fetches a picture the viewer may be about to show, without opening it.
    ///
    /// `prepareView` answers with a path when this device already has the bytes; an empty answer
    /// means it does not, and the download starts. The facade refuses a second transfer for a file
    /// already in flight, so calling this again from a later event is harmless.
    func warmPreview(_ file: FileSnapshot) {
        if isDownloading(file) { return }
        prepareView(file) { [weak self] path, message in
            guard path == nil, message == nil, let self else { return }
            if self.isDownloading(file) { return }
            self.download(file)
        }
    }

    /// Whether a transfer for this file is running, so a warm-up does not start a second one.
    private func isDownloading(_ file: FileSnapshot) -> Bool {
        downloads.contains { $0.remoteFileId == file.remoteFileId && $0.isDownloading }
    }

    /// Surfaces a failure from a screen that has no row of its own to mark.
    func report(_ message: String) {
        lastError = message
    }

    /// The name of a remote file, looked up from whatever list already has it.
    ///
    /// Downloads carry only a remote id, and a progress row without a name is not readable when more
    /// than one is running.
    func fileName(forRemoteId remoteFileId: String) -> String {
        for rows in filesByChat.values {
            if let match = rows.first(where: { $0.remoteFileId == remoteFileId }) {
                return match.fileName
            }
        }
        if let match = savedFiles.first(where: { $0.remoteFileId == remoteFileId }) {
            return match.fileName
        }
        return "文件"
    }

    // ---- encryption settings --------------------------------------------------------------

    /// Reads the current switches and key state.
    ///
    /// Called both when the sheet opens and after every change, so the screen always renders what
    /// the facade actually holds rather than what the last tap assumed.
    func reloadSettings() {
        settings = facade?.settingsSnapshot()
    }

    // ---- saved account --------------------------------------------------------------------

    /// What this device knows about the last account, for the "use it again" offer.
    ///
    /// Deliberately not an auto-fill. The same phone may be signing into a second account, and
    /// silently prefilled secrets turn that into a mistake nobody notices until Telegram accepts
    /// the wrong account. The sign-in screen offers this as one explicit button instead.
    struct SavedIdentity {
        let apiId: String
        let apiHash: String
        let phone: String
        let password: String?

        var summary: String {
            phone.isEmpty ? "已保存的 api_id / api_hash" : phone
        }
    }

    var savedIdentity: SavedIdentity? {
        guard let apiId = KeychainStore.load(.apiId),
              let apiHash = KeychainStore.load(.apiHash) else { return nil }
        return SavedIdentity(
            apiId: apiId,
            apiHash: apiHash,
            phone: KeychainStore.load(.phone) ?? "",
            password: KeychainStore.load(.password)
        )
    }

    /// Forgets the account, the number and the password - not the keys.
    ///
    /// Narrow on purpose: the root key and the session key are what make the existing files legible
    /// and the session database openable, so deleting those to "sign out" would cost the library.
    func forgetSavedAccount() {
        KeychainStore.delete(.apiId)
        KeychainStore.delete(.apiHash)
        KeychainStore.delete(.phone)
        KeychainStore.delete(.password)
        hasSavedAccount = false
    }

    /// Whether the viewer may fetch the media beside the one on screen.
    var prefetchNeighbors: Bool {
        settings?.prefetchNeighbors ?? true
    }

    func setPrefetchNeighbors(_ enabled: Bool, done: @escaping (String?) -> Void) {
        facade?.setPrefetchNeighbors(enabled: enabled, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSettings()
            done(message)
        })
    }

    /// The file row behind a remote id, when some drive list still holds it.
    ///
    /// Only the drive lists: a saved (downloaded) entry is a different type, and faking a row from
    /// one would mean inventing a caption and a message id that the preview then trusts. A transfer
    /// started from 已保存 simply shows the neutral icon.
    func file(forRemoteId remoteFileId: String) -> FileSnapshot? {
        for rows in filesByChat.values {
            if let match = rows.first(where: { $0.remoteFileId == remoteFileId }) { return match }
        }
        return nil
    }

    func setEncryptFiles(_ enabled: Bool, done: @escaping (String?) -> Void) {
        facade?.setEncryptFiles(enabled: enabled, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSettings()
            done(message)
        })
    }

    /// Records which channel holds the key backup.
    ///
    /// Picking is separate from writing the backup on purpose: the choice has to be made before
    /// encryption can even be offered, and a user who has not created a backup yet still needs a
    /// way to say where it should go.
    func setBackupChat(_ chatId: Int64, done: @escaping (String?) -> Void) {
        facade?.setBackupChat(chatId: chatId, onResult: { [weak self] message in
            self?.reloadSettings()
            done(message)
        })
    }

    /// Lists every key backup in the channel, newest first.
    func scanKeyBackups(_ chatId: Int64, done: @escaping ([KeyBackupEntry]?, String?) -> Void) {
        facade?.scanKeyBackups(chatId: chatId, onResult: { entries, message in
            done(entries, message)
        })
    }

    func deleteKeyBackup(chatId: Int64, messageId: Int64, done: @escaping (String?) -> Void) {
        facade?.deleteKeyBackup(chatId: chatId, messageId: messageId, onResult: { message in
            done(message)
        })
    }

    /// Writes the backup file into Documents and returns its path for the share sheet.
    func exportKeyBackup(done: @escaping (String?, String?) -> Void) {
        facade?.exportKeyBackup(onResult: { path, message in
            if let message { self.lastError = message }
            done(path, message)
        })
    }

    /// Copies the engine log into Documents and returns its path for the share sheet.
    ///
    /// The file is not offered only from the starting screen any more: the failures worth reading
    /// happen after sign-in, when that screen is gone.
    func exportLogs(done: @escaping (String?, String?) -> Void) {
        facade?.exportLogs(onResult: { path, message in
            if let message { self.lastError = message }
            done(path, message)
        })
    }

    /// The tail of the engine log, for the in-app viewer. The file is capped on the Kotlin side;
    /// reading the last 64K characters is plenty to see a startup, a send or a download.
    func readLogTail() -> String {
        facade?.readLogTail(maxChars: Int32(64 * 1024)) ?? ""
    }

    func importKeyBackup(path: String, passphrase: String, done: @escaping (String?) -> Void) {
        facade?.importKeyBackup(path: path, passphrase: passphrase, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSettings()
            done(message)
        })
    }

    /// Writes the passphrase-protected content key into the drive.
    ///
    /// The passphrase is not kept anywhere in the shell. It exists for the duration of this call
    /// and the one that restores, and that is the point: the whole backup scheme assumes only the
    /// user holds it.
    func createKeyBackup(passphrase: String, hint: String, done: @escaping (String?) -> Void) {
        facade?.createKeyBackup(passphrase: passphrase, hint: hint, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSettings()
            done(message)
        })
    }

    func restoreKeyBackup(passphrase: String, done: @escaping (String?) -> Void) {
        facade?.restoreKeyBackup(passphrase: passphrase, onResult: { [weak self] message in
            if let message { self?.lastError = message }
            self?.reloadSettings()
            done(message)
        })
    }

    func loadKeyBackupHint(done: @escaping (String?, String?) -> Void) {
        facade?.loadKeyBackupHint(onResult: done)
    }

    // ---- proxy ----------------------------------------------------------------------------

    func reloadProxy() {
        proxy = facade?.proxySnapshot()
    }

    /// Saves a route.
    ///
    /// `password` and `secret` are optional so the form can say "leave the stored one alone": a nil
    /// means keep, an empty string means clear, and anything else replaces. The form never shows the
    /// stored credential - only whether one exists - so passing nil is the normal case.
    func saveProxy(type: String,
                   host: String,
                   port: Int32,
                   username: String,
                   password: String?,
                   secret: String?,
                   done: @escaping (String?) -> Void) {
        facade?.saveProxy(type: type,
                          host: host,
                          port: port,
                          username: username,
                          password: password,
                          secret: secret,
                          onResult: { [weak self] message in
            self?.reloadProxy()
            done(message)
        })
    }

    func setProxyEnabled(_ enabled: Bool, done: @escaping (String?) -> Void) {
        facade?.setProxyEnabled(enabled: enabled, onResult: { [weak self] message in
            self?.reloadProxy()
            done(message)
        })
    }

    func clearProxy(done: @escaping (String?) -> Void) {
        facade?.clearProxy(onResult: { [weak self] message in
            self?.reloadProxy()
            done(message)
        })
    }

    /// Parses a proxy link without saving it, so the form can show what it found first.
    func parseProxyLink(_ link: String) -> ProxyPayload? {
        facade?.parseProxyLink(link: link)
    }

    /// Every saved route, with this session's test result attached.
    ///
    /// Reloaded after each mutation rather than patched in place: the facade owns both the list and
    /// the "which one is dialled" bit, and two sources of truth for that is how a row ends up
    /// looking active while something else is being used.
    func reloadProxyProfiles() {
        proxies = facade?.proxyProfiles() ?? []
    }

    func saveProxyProfile(id: String?,
                          label: String,
                          type: String,
                          host: String,
                          port: Int32,
                          username: String,
                          password: String?,
                          secret: String?,
                          done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还在启动，请稍后再试。")
            return
        }
        facade.saveProxyProfile(id: id,
                                label: label,
                                type: type,
                                host: host,
                                port: port,
                                username: username,
                                password: password,
                                secret: secret,
                                onResult: { [weak self] message in
            self?.reloadProxyProfiles()
            done(message)
        })
    }

    /// Switches to [id], or to a direct connection when it is nil.
    func activateProxyProfile(_ id: String?, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还在启动，请稍后再试。")
            return
        }
        facade.activateProxyProfile(id: id, onResult: { [weak self] message in
            self?.reloadProxyProfiles()
            done(message)
        })
    }

    func deleteProxyProfile(_ id: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还在启动，请稍后再试。")
            return
        }
        facade.deleteProxyProfile(id: id, onResult: { [weak self] message in
            self?.reloadProxyProfiles()
            done(message)
        })
    }

    /// Measures [id] without switching to it, then reloads so the row shows the number.
    func testProxyProfile(_ id: String, done: @escaping (String?) -> Void) {
        guard let facade else {
            done("应用还在启动，请稍后再试。")
            return
        }
        facade.testProxyProfile(id: id, onResult: { [weak self] message in
            self?.reloadProxyProfiles()
            done(message)
        })
    }

    /// Reached from the facade exactly on the main thread.
    fileprivate final class Observer: NSObject, IosAppObserver {
        private weak var model: AppModel?

        init(model: AppModel) {
            self.model = model
        }

        // The facade invokes these on the main queue, but the protocol methods are
        // nonisolated, so Swift rejects touching @MainActor state directly. Hops are cheap
        // and keep the code correct even if the facade's dispatch ever changes.
        func onAuthChanged(state: AuthSnapshot) {
            Task { @MainActor in model?.auth = state }
        }

        func onConnectionChanged(state: ConnectionSnapshot) {
            Task { @MainActor in model?.connection = state }
        }

        func onDrivesChanged(drives: [DriveSnapshot]) {
            Task { @MainActor in
                model?.drives = drives
                model?.rememberDrives(drives.map { $0.chatId })
            }
        }

        func onDownloadsChanged(downloads: [DownloadSnapshot]) {
            Task { @MainActor in model?.downloads = downloads }
        }

        func onUploadsChanged(uploads: [UploadSnapshot]) {
            Task { @MainActor in model?.uploads = uploads }
        }

        func onFilesChanged(chatId: Int64, files: [FileSnapshot]) {
            Task { @MainActor in
                model?.filesByChat[chatId] = files
                // Rebuilt here, not in the view: the groups are a projection of these rows, so
                // whatever changes the rows must refresh them in the same step. A view-side
                // `onChange` would fire once per batch and could draw a group before its files.
                model?.refreshGroups(chatId: chatId)
            }
        }
    }
}
