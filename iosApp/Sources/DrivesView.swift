import SwiftUI
import Shared

struct DrivesView: View {
    @EnvironmentObject private var model: AppModel
    @State private var creating = false
    @State private var name = ""

    var body: some View {
        List {
            Section {
                if model.drives.isEmpty {
                    Text("No drives yet. A drive is a Telegram supergroup TeleDrive keeps your files in.")
                        .foregroundStyle(.secondary)
                }
                ForEach(model.drives, id: \.chatId) { drive in
                    NavigationLink {
                        FilesView(drive: drive)
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(drive.title)
                            Text("\(drive.documentCount) files")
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
            }
            if let error = model.lastError {
                Section { Text(error).foregroundStyle(.red) }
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
        .alert("New drive", isPresented: $creating) {
            TextField("Name", text: $name)
            Button("Create") {
                model.createDrive(name) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("Cancel", role: .cancel) {}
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
                Button {
                    showingImporter = true
                } label: {
                    Image(systemName: "plus")
                }
                .disabled(model.uploadInProgress)
            }
        }
        .overlay {
            if model.uploadInProgress {
                ProgressView("Uploading…")
            }
        }
        .fileImporter(
            isPresented: $showingImporter,
            // `.data` alone rejects most of what a phone actually holds: photos and videos live in
            // the Photos library and are handed over as image/movie UTIs, which are not guaranteed
            // to conform to public.data. That is why picking a picture did nothing at all.
            allowedContentTypes: [.item],
            allowsMultipleSelection: false
        ) { result in
            guard case .success(let urls) = result, let url = urls.first else { return }
            let gotAccess = url.startAccessingSecurityScopedResource()
            defer { if gotAccess { url.stopAccessingSecurityScopedResource() } }
            model.upload(url, to: drive) { [weak model] _ in
                // Refresh the first page so the new file appears without a manual pull.
                DispatchQueue.main.async {
                    model?.reloadFirstPage = true
                }
            }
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
                    title: "Empty drive",
                    message: "Files you add from the Telegram app will show up here."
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
            Text(file.fileName).lineLimit(1)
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

    @ViewBuilder
    private var action: some View {
        if let progress {
            if progress.isCompleted {
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
            } else if progress.isDownloading {
                Button("Cancel") { model.cancel(file) }.buttonStyle(.bordered)
            } else if progress.isFailed {
                Button("Retry") { model.download(file) }.buttonStyle(.bordered)
            } else {
                Button("Download") { model.download(file) }.buttonStyle(.bordered)
            }
        } else {
            Button("Download") { model.download(file) }.buttonStyle(.bordered)
        }
    }

    private var sizeText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: file.sizeBytes)
    }
}
