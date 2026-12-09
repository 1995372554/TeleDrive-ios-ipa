import SwiftUI
import Shared
import AVFoundation
import PhotosUI
import UniformTypeIdentifiers
import UIKit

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
    /// Chat ids of the user's storage drives. TDLib keeps no notion of "my storage chats",
    /// so the shell owns the list, persists it, and hands it back on refresh.
    @Published var driveIds: [Int64] = []
    /// Set while an upload is in flight; DrivesView shows the state instead of a silent gap.
    @Published var uploadInProgress = false
    /// FilesView consumes this to reload its first page after an upload lands.
    @Published var reloadFirstPage = false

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
        // Passes the remembered ids as a hint and still searches, so a drive created on another
        // platform shows up even though this install has never seen its chat id.
        // Kotlin's List<Long> bridges as [KotlinLong]; [Int64] is not accepted implicitly.
        let chatIds: [KotlinLong] = driveIds.map { KotlinLong(value: $0) }
        facade?.refreshDrives(chatIds: chatIds, onResult: { [weak self] message in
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

    /// Pages one drive. `fromMessageId` 0 starts from the newest message.
    func loadFiles(chatId: Int64,
                   fromMessageId: Int64,
                   done: @escaping (FilePageSnapshot?, String?) -> Void) {
        facade?.listFiles(chatId: chatId, fromMessageId: fromMessageId, limit: 50, onResult: done)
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
    func upload(_ sourceURL: URL, to drive: DriveSnapshot, done: @escaping (String?) -> Void) {
        let mime = UTType(filenameExtension: sourceURL.pathExtension)?.preferredMIMEType
            ?? "application/octet-stream"
        copyAndUpload(sourceURL: sourceURL,
                      fileName: sourceURL.lastPathComponent,
                      mimeType: mime,
                      to: drive,
                      done: done)
    }

    /// Uploads an item picked from the photo library.
    ///
    /// Photos and videos live in the library and are not files on disk, which is why a
    /// `fileImporter` cannot see them at all - it opens the Files browser and nothing else. The
    /// picker hands over the bytes instead, and the item's own UTType decides the media kind.
    func upload(picked item: PhotosPickerItem, to drive: DriveSnapshot, done: @escaping (String?) -> Void) {
        Task { @MainActor in
            uploadInProgress = true
            do {
                guard let data = try await item.loadTransferable(type: Data.self) else {
                    uploadInProgress = false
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
                sendUpload(localPath: url.path,
                           fileName: name,
                           mimeType: mime,
                           width: size.width,
                           height: size.height,
                           duration: size.duration,
                           to: drive,
                           done: done)
            } catch {
                uploadInProgress = false
                done(error.localizedDescription)
            }
        }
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

    private func copyAndUpload(sourceURL: URL,
                               fileName: String,
                               mimeType: String,
                               to drive: DriveSnapshot,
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
        uploadInProgress = true
        sendUpload(localPath: copyURL.path,
                   fileName: fileName,
                   mimeType: mimeType,
                   width: 0,
                   height: 0,
                   duration: 0,
                   to: drive,
                   done: done)
    }

    /// Single upload path. Both entry points end here, so the progress flag, the error surface and
    /// the post-upload refresh cannot drift apart between them.
    private func sendUpload(localPath: String,
                            fileName: String,
                            mimeType: String,
                            width: Int32,
                            height: Int32,
                            duration: Int32,
                            to drive: DriveSnapshot,
                            done: @escaping (String?) -> Void) {
        uploadInProgress = true
        facade?.uploadFile(
            localPath: localPath,
            fileName: fileName,
            mimeType: mimeType,
            width: width,
            height: height,
            durationSeconds: duration,
            chatId: drive.chatId,
            onResult: { [weak self] message in
                DispatchQueue.main.async {
                    self?.uploadInProgress = false
                    if let message {
                        self?.lastError = message
                    } else {
                        // The new message exists server-side; reload the first page so it shows.
                        self?.reloadFirstPage = true
                        self?.refreshDrives()
                    }
                    done(message)
                }
            }
        )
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
            Task { @MainActor in
                model?.drives = drives
                model?.rememberDrives(drives.map { $0.chatId })
            }
        }

        func onDownloadsChanged(downloads: [DownloadSnapshot]) {
            Task { @MainActor in model?.downloads = downloads }
        }
    }
}
