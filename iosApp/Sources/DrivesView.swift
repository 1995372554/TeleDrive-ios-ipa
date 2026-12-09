import SwiftUI
import Shared
import PhotosUI

struct DrivesView: View {
    @EnvironmentObject private var model: AppModel
    @State private var creating = false
    @State private var name = ""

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
        .refreshable { model.refreshDrives() }
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    name = ""
                    creating = true
                } label: {
                    Image(systemName: "plus")
                }
            }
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

    @State private var files: [FileSnapshot] = []
    @State private var nextFrom: Int64 = 0
    @State private var loading = false
    @State private var showingImporter = false
    @State private var pickingPhoto = false
    @State private var pickedItem: PhotosPickerItem?

    var body: some View {
        List {
            ForEach(files, id: \.remoteFileId) { file in
                FileRow(file: file)
            }
            if nextFrom != 0 {
                ProgressView()
                    .frame(maxWidth: .infinity)
                    .task { loadMore() }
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
        .overlay {
            if model.uploadInProgress {
                ProgressView("正在上传…")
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
            if files.isEmpty { reload() }
            if model.reloadFirstPage {
                model.reloadFirstPage = false
                reload()
            }
        }
        .overlay {
            if files.isEmpty && !loading {
                ContentUnavailableViewCompat(
                    title: "驱动器是空的",
                    message: "在 Telegram 里往这个频道发送的文件也会显示在这里。"
                )
            }
        }
    }

    private func reload() {
        files = []
        nextFrom = 0
        loadMore()
    }

    private func loadMore() {
        guard !loading else { return }
        loading = true
        // FilePageSnapshot already carries nextFromMessageId, so the callback is (page, error).
        model.loadFiles(chatId: drive.chatId, fromMessageId: nextFrom) { page, message in
            loading = false
            if let message {
                model.lastError = message
                return
            }
            if let page {
                files.append(contentsOf: page.files)
                nextFrom = page.nextFromMessageId
            }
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

private struct FileRow: View {
    let file: FileSnapshot
    @EnvironmentObject private var model: AppModel

    private var progress: DownloadSnapshot? {
        model.downloads.first { $0.remoteFileId == file.remoteFileId }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: iconName)
                    .foregroundStyle(.secondary)
                Text(file.fileName).lineLimit(1)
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
        .padding(.vertical, 2)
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
