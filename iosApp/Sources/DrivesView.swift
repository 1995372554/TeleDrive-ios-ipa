import SwiftUI
import Shared
import PhotosUI
import UIKit

struct DrivesView: View {
    @EnvironmentObject private var model: AppModel
    @State private var creating = false
    @State private var name = ""
    @State private var showingSettings = false

    var body: some View {
        List {
            Section {
                if model.drives.isEmpty {
                    Text("还没有驱动器。驱动器是 TeleDrive 用来存放文件的 Telegram 频道。")
                        .foregroundStyle(.secondary)
                }
                ForEach(model.drives, id: \.chatId) { drive in
                    NavigationLink {
                        FilesView(drive: drive)
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(drive.title)
                            Text("\(drive.documentCount) 个文件")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                .onDelete { indexSet in
                    for index in indexSet {
                        let drive = model.drives[index]
                        model.deleteDrive(drive.chatId) { message in
                            if let message { model.lastError = message }
                        }
                    }
                }
            } footer: {
                // Discovery now scans the account, so an empty list is a real answer, not a
                // sign that the previous channel was skipped.
                Text("下拉可重新扫描账号中的驱动器。在其他设备上创建的驱动器会自动出现。")
            }
            if let error = model.lastError {
                Section { Text(error).foregroundStyle(.red) }
            }
            Section {
                Text("版本 " + Bundle.main.versionString)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("TeleDrive")
        .refreshable { model.recountDrives() }
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    model.reloadSettings()
                    showingSettings = true
                } label: {
                    Image(systemName: "gearshape")
                }
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    name = ""
                    creating = true
                } label: {
                    Image(systemName: "plus")
                }
            }
        }
        .sheet(isPresented: $showingSettings) {
            EncryptionSettingsView()
        }
        .alert("新建驱动器", isPresented: $creating) {
            TextField("名称", text: $name)
            Button("创建") {
                model.createDrive(name) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        }
        .task { model.refreshDrives() }
    }
}

struct FilesView: View {
    let drive: DriveSnapshot
    @EnvironmentObject private var model: AppModel

    @State private var nextFrom: Int64 = 0
    @State private var loading = false
    @State private var showingImporter = false
    @State private var pickingPhoto = false
    @State private var pickedItem: PhotosPickerItem?
    @State private var confirmDelete: [FileSnapshot] = []
    @State private var showingConfirmDelete = false

    /// The list lives in the model, not here. An upload inserts its own row into
    /// `model.filesByChat`, and a view-owned array would never hear about it.
    private var files: [FileSnapshot] { model.files(for: drive.chatId) }

    /// Rows still in flight for this drive, newest first.
    private var uploads: [UploadSnapshot] {
        model.uploads.filter { $0.chatId == drive.chatId && !$0.isCompleted }
    }

    var body: some View {
        ScrollViewReader { proxy in
            List {
                if !uploads.isEmpty {
                    Section("正在上传") {
                        ForEach(uploads, id: \.localId) { upload in
                            UploadRow(upload: upload)
                        }
                    }
                }
                Section {
                    ForEach(files, id: \.messageId) { file in
                        FileRow(file: file)
                            .id(file.messageId)
                            .contextMenu {
                                Button {
                                    model.download(file)
                                } label: {
                                    Label("打开 / 下载", systemImage: "arrow.down.circle")
                                }
                                Button(role: .destructive) {
                                    // Deliberately two steps. Deleting removes the message from
                                    // Telegram for every device, so a long press alone must not
                                    // be able to do it.
                                    confirmDelete = [file]
                                    showingConfirmDelete = true
                                } label: {
                                    Label("删除", systemImage: "trash")
                                }
                            }
                    }
                    if nextFrom != 0 {
                        ProgressView()
                            .frame(maxWidth: .infinity)
                            .task { loadMore() }
                    }
                }
            }
            .onChange(of: files.first?.messageId) { newest in
                // Only scroll when the new head is the file this device just uploaded. A plain
                // refresh also moves the head (another device added something), and jumping the
                // list under the user's finger in that case reads as a bug.
                //
                // Matched by name, not by the completed-upload record: the facade retires that
                // record the moment it inserts the row, so it is already gone by the time this
                // runs. The marker is consumed here, which is what keeps one upload to one scroll.
                guard let newest, let head = files.first else { return }
                guard model.consumeUploadMarker(chatId: drive.chatId, fileName: head.fileName) else {
                    return
                }
                withAnimation { proxy.scrollTo(newest, anchor: .top) }
            }
        }
        .navigationTitle(drive.title)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                // Two entry points on purpose. A single `fileImporter` can only ever open the
                // Files browser: photo-library items are not files, so the album was unreachable
                // no matter what content types were allowed.
                Menu {
                    Button {
                        pickingPhoto = true
                    } label: {
                        Label("照片或视频", systemImage: "photo.on.rectangle")
                    }
                    Button {
                        showingImporter = true
                    } label: {
                        Label("从“文件”中选择", systemImage: "folder")
                    }
                } label: {
                    Image(systemName: "plus")
                }
                .disabled(model.uploadInProgress)
            }
        }
        .photosPicker(
            isPresented: $pickingPhoto,
            selection: $pickedItem,
            matching: .any(of: [.images, .videos]),
            photoLibrary: .shared()
        )
        .onChange(of: pickedItem) { item in
            guard let item else { return }
            pickedItem = nil
            model.upload(picked: item, to: drive) { _ in }
        }
        .fileImporter(
            isPresented: $showingImporter,
            // `.data` alone rejects most of what a phone actually holds. `.item` keeps documents,
            // archives and anything else the Files app can hand over.
            allowedContentTypes: [.item],
            allowsMultipleSelection: false
        ) { result in
            guard case .success(let urls) = result, let url = urls.first else { return }
            let gotAccess = url.startAccessingSecurityScopedResource()
            defer { if gotAccess { url.stopAccessingSecurityScopedResource() } }
            model.upload(url, to: drive) { _ in }
        }
        .refreshable { reload() }
        .task {
            // Always asks, even when this drive's rows are already in memory. The cached page is
            // published first, so nothing flickers; the request then only confirms the head and
            // brings in anything another device added since. Skipping the call when `files` was
            // non-empty (the earlier behaviour) meant a drive reopened from the list never saw new
            // files until the next cold start.
            reload()
        }
        .overlay {
            if files.isEmpty && uploads.isEmpty && !loading {
                ContentUnavailableViewCompat(
                    title: "驱动器是空的",
                    message: "在 Telegram 里往这个频道发送的文件也会显示在这里。"
                )
            }
        }
        .confirmationDialog(
            deleteTitle,
            isPresented: $showingConfirmDelete,
            titleVisibility: .visible
        ) {
            Button("删除", role: .destructive) {
                model.deleteFiles(confirmDelete, chatId: drive.chatId) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("这会把文件从 Telegram 频道里永久删除，其他设备上也会消失。")
        }
    }

    private var deleteTitle: String {
        if confirmDelete.count == 1, let only = confirmDelete.first {
            return "删除“\(only.fileName)”？"
        }
        return "删除 \(confirmDelete.count) 个文件？"
    }

    private func reload() {
        nextFrom = 0
        loadMore()
    }

    private func loadMore() {
        guard !loading else { return }
        loading = true
        // The cursor arrives with the page; the published list is what the view draws.
        model.loadFiles(chatId: drive.chatId, fromMessageId: nextFrom) {
            loading = false
            nextFrom = model.nextFrom(for: drive.chatId)
        }
    }
}

/// `ContentUnavailableView` is iOS 17+; the deployment target is 16.0.
private struct ContentUnavailableViewCompat: View {
    let title: String
    let message: String

    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: "tray").font(.largeTitle).foregroundStyle(.secondary)
            Text(title).font(.headline)
            Text(message)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        .padding()
    }
}

/// One in-flight upload: its own progress bar, its own retry, its own dismiss.
///
/// Separate from `FileRow` on purpose - a row that has not reached the server yet has no message
/// id, so it cannot live in the file list without breaking every keyed lookup there.
private struct UploadRow: View {
    let upload: UploadSnapshot
    @EnvironmentObject private var model: AppModel

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: "arrow.up.circle")
                    .foregroundStyle(.secondary)
                Text(upload.fileName).lineLimit(1)
                Spacer()
                action
            }
            if upload.isUploading {
                ProgressView(value: upload.fraction)
                Text(progressText)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else if upload.isFailed {
                // The message is the reason from Kotlin, already localised where it could be.
                // It is a non-optional String, so an empty one means "no reason was reported".
                Text(upload.message.isEmpty ? "上传失败。" : upload.message)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding(.vertical, 2)
    }

    @ViewBuilder
    private var action: some View {
        if upload.isUploading {
            // Not "cancel": TDLib has no safe way to abandon a send half-way, and stopping it
            // leaves a partial file on the server. This hides the row; the transfer finishes and
            // the file still lands in the drive.
            Button("隐藏") { model.dismissUpload(upload) }
                .buttonStyle(.bordered)
        } else if upload.isFailed {
            // The picked bytes are still on disk, so retry does not need a second trip to the
            // photo picker.
            Button("重试") { model.retryUpload(upload) }
                .buttonStyle(.bordered)
            Button {
                model.dismissUpload(upload)
            } label: {
                Image(systemName: "xmark")
            }
            .buttonStyle(.borderless)
        }
    }

    private var progressText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        let sent = formatter.string(fromByteCount: upload.transferredBytes)
        guard upload.totalBytes > 0 else { return sent }
        let total = formatter.string(fromByteCount: upload.totalBytes)
        return "\(sent) / \(total)"
    }
}

private struct FileRow: View {
    let file: FileSnapshot
    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?
    @State private var showingDetail = false

    private var progress: DownloadSnapshot? {
        model.downloads.first { $0.remoteFileId == file.remoteFileId }
    }

    var body: some View {
        Button {
            showingDetail = true
        } label: {
            HStack(spacing: 10) {
                preview
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Image(systemName: iconName)
                            .foregroundStyle(.secondary)
                        Text(file.fileName).lineLimit(1)
                        if file.encrypted {
                            Image(systemName: file.locked ? "lock.slash" : "lock.fill")
                                .font(.caption)
                                .foregroundStyle(file.locked ? Color.orange : Color.secondary)
                        }
                    }
                    HStack {
                        Text(sizeText).font(.caption).foregroundStyle(.secondary)
                        Spacer()
                        action
                    }
                    // The Bool flags come from Kotlin, so no comparison against an enum instance is
                    // involved and no exhaustive switch is needed.
                    if let progress, progress.isDownloading {
                        ProgressView(value: progress.fraction)
                    }
                }
            }
        }
        .buttonStyle(.plain)
        .padding(.vertical, 2)
        .sheet(isPresented: $showingDetail) {
            FileDetailView(file: file, thumbnail: thumbnail)
        }
        // Asked for once per row and kept, because TDLib caches the generated preview itself; a
        // second request for the same file would only cost a round trip.
        .task {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            model.thumbnail(chatId: file.chatId, messageId: file.messageId) { data in
                if let data, let image = UIImage(data: data) {
                    thumbnail = image
                }
            }
        }
    }

    /// A 56pt square: the preview or an icon, so every row lines up whether or not it has one.
    @ViewBuilder
    private var preview: some View {
        Group {
            if let thumbnail {
                Image(uiImage: thumbnail)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
            } else {
                Image(systemName: iconName)
                    .font(.title3)
                    .foregroundStyle(.secondary)
            }
        }
        .frame(width: 56, height: 56)
        .background(Color.secondary.opacity(0.12))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }

    /// Photos and videos are now stored as such, so the row can say so instead of showing every
    /// entry as a generic document.
    private var iconName: String {
        let mime = file.mimeType.lowercased()
        if mime.hasPrefix("image/") { return "photo" }
        if mime.hasPrefix("video/") { return "video" }
        return "doc"
    }

    @ViewBuilder
    private var action: some View {
        if let progress {
            if progress.isCompleted {
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
            } else if progress.isDownloading {
                Button("取消") { model.cancel(file) }.buttonStyle(.bordered)
            } else if progress.isFailed {
                Button("重试") { model.download(file) }.buttonStyle(.bordered)
            } else {
                Button("下载") { model.download(file) }.buttonStyle(.bordered)
            }
        } else {
            Button("下载") { model.download(file) }.buttonStyle(.bordered)
        }
    }

    private var sizeText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: file.sizeBytes)
    }
}

/// Full metadata for one file, plus its preview when Telegram has one.
///
/// The image is whatever the row already fetched, so opening this is instant; nothing is
/// downloaded until the user asks for the file itself.
private struct FileDetailView: View {
    let file: FileSnapshot
    let thumbnail: UIImage?
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationView {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if let downloadedImage {
                        // The full picture, once the file is on disk. Kept separate from the row's
                        // preview above: that one is Telegram's small preview, this is the real
                        // bytes the user just downloaded.
                        Image(uiImage: downloadedImage)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(maxWidth: .infinity)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    } else if let thumbnail {
                        Image(uiImage: thumbnail)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(maxWidth: .infinity)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    }
                    VStack(alignment: .leading, spacing: 10) {
                        detail("名称", file.fileName)
                        detail("类型", file.mimeType.isEmpty ? "未知" : file.mimeType)
                        detail("大小", sizeText)
                        detail("上传时间", dateText)
                        if file.encrypted {
                            detail("加密", file.locked ? "已加密（本机缺少密钥）" : "已加密")
                        }
                        if !file.caption.isEmpty {
                            detail("说明", file.caption)
                        }
                    }
                    Button {
                        model.download(file)
                    } label: {
                        Label(downloadedPath == nil ? "保存到本机" : "重新下载",
                              systemImage: "arrow.down.circle")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    if let downloadedPath {
                        Text("已保存到 " + downloadedPath)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                        ShareLink(item: URL(fileURLWithPath: downloadedPath)) {
                            Label("分享 / 导出", systemImage: "square.and.arrow.up")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                    }
                }
                .padding()
            }
            .navigationTitle("文件详情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }

    /// Where this file already landed, if a finished download says so.
    ///
    /// Read from the model rather than held in `@State` so reopening the sheet - or opening a
    /// second sheet for the same file - does not start out believing nothing was downloaded.
    private var downloadedPath: String? {
        model.downloads.first {
            $0.remoteFileId == file.remoteFileId && $0.isCompleted && !$0.localPath.isEmpty
        }?.localPath
    }

    /// The downloaded bytes, when they are an image this device can decode.
    ///
    /// Loading from disk each time the sheet opens is deliberate: a full-size photo held in the
    /// row's thumbnail state would keep tens of megabytes alive for as long as the list does.
    private var downloadedImage: UIImage? {
        guard file.mimeType.lowercased().hasPrefix("image/"),
              let path = downloadedPath else { return nil }
        return UIImage(contentsOfFile: path)
    }

    private func detail(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top) {
            Text(label)
                .foregroundStyle(.secondary)
                .frame(width: 68, alignment: .leading)
            Text(value)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .font(.subheadline)
    }

    private var sizeText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: file.sizeBytes)
    }

    /// `dateSeconds` is Telegram's unix timestamp, so it is converted here rather than formatted
    /// in Kotlin, where the locale would be ICU's rather than the device's.
    private var dateText: String {
        guard file.dateSeconds > 0 else { return "未知" }
        let date = Date(timeIntervalSince1970: TimeInterval(file.dateSeconds))
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        return formatter.string(from: date)
    }
}
