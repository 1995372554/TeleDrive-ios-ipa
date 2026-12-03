import SwiftUI
import Shared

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
    @Published var lastError: String?
    @Published var lastSavedPath: String?

    private var facade: IosAppFacade?
    /// Held so the observer outlives the call that registered it and cannot be deallocated
    /// while Kotlin still holds a reference to it.
    private var observer: Observer?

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
            let facade = IosAppFacade(
                rootKeyBase64: stored,
                directories: directories,
                clientVersion: Bundle.main.versionString
            )
            if let replacement = facade.rootKeyBase64ToPersist {
                try KeychainStore.storeRootKey(replacement)
            }

            let observer = Observer(model: self)
            facade.setObserver(observer: observer)
            facade.start()
            self.observer = observer
            self.facade = facade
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
        facade?.submitCredentials(apiId: id, apiHash: apiHash, onResult: done)
    }

    func submitPhone(_ phone: String, done: @escaping (String?) -> Void) {
        facade?.submitPhoneNumber(phoneNumber: phone, onResult: done)
    }

    func submitCode(_ code: String, done: @escaping (String?) -> Void) {
        facade?.submitCode(code: code, onResult: done)
    }

    func submitPassword(_ password: String, done: @escaping (String?) -> Void) {
        facade?.submitPassword(password: password, onResult: done)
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

    func resendCode() {
        facade?.resendCode(onResult: { _ in })
    }

    // ---- drives and files -----------------------------------------------------------------

    func refreshDrives() {
        facade?.refreshDrives(onResult: { [weak self] message in
            if let message { self?.lastError = message }
        })
    }

    /// Pages one drive. `fromMessageId` 0 starts from the newest message.
    func loadFiles(chatId: Int64,
                   fromMessageId: Int64,
                   done: @escaping (FilePageSnapshot?, String?) -> Void) {
        facade?.listFiles(chatId: chatId, fromMessageId: fromMessageId, limit: 50, onResult: done)
    }

    func createDrive(_ label: String, done: @escaping (String?) -> Void) {
        facade?.createDrive(label: label, onResult: { _, message in done(message) })
    }

    func deleteDrive(_ chatId: Int64, done: @escaping (String?) -> Void) {
        facade?.deleteDrive(chatId: chatId, onResult: done)
    }

    func download(_ file: FileSnapshot) {
        facade?.downloadFile(remoteFileId: file.remoteFileId, onResult: { [weak self] path, message in
            if let message {
                self?.lastError = message
            } else if let path {
                self?.lastError = nil
                self?.lastSavedPath = path
            }
        })
    }

    func cancel(_ file: FileSnapshot) {
        facade?.cancelDownload(remoteFileId: file.remoteFileId)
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
            Task { @MainActor in model?.drives = drives }
        }

        func onDownloadsChanged(downloads: [DownloadSnapshot]) {
            Task { @MainActor in model?.downloads = downloads }
        }
    }
}
