import SwiftUI
import Shared

/// The files this device has actually downloaded and kept.
///
/// The list used to be a fiction: a download that finished left a row that disappeared on relaunch,
/// so "the files I downloaded are gone" was literally true. This reads the persisted history, so it
/// survives a restart, and it is the one screen that can free the space those files take.
struct SavedFilesView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var previewPath: String?
    @State private var pendingDelete: SavedFile?
    @State private var showingClear = false

    private var totalBytes: Int64 {
        model.savedFiles.reduce(0) { $0 + $1.sizeBytes }
    }

    var body: some View {
        NavigationStack {
            List {
                if model.savedFiles.isEmpty {
                    Section {
                        Text("还没有下载过文件。文件列表里点“下载”，完成后就会出现在这里。")
                            .foregroundStyle(.secondary)
                    }
                }
                Section {
                    ForEach(model.savedFiles, id: \.remoteFileId) { file in
                        row(file)
                    }
                } header: {
                    HStack {
                        Text("已下载")
                        Spacer()
                        Text("\(model.savedFiles.count) 个 · \(formatBytes(totalBytes))")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                } footer: {
                    Text("删除只移除这台设备上的副本，Telegram 频道里的原文件不受影响。")
                        .font(.caption2)
                }
            }
            .navigationTitle("已下载")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button("完成") { dismiss() }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        showingClear = true
                    } label: {
                        Image(systemName: "trash")
                    }
                    .disabled(model.savedFiles.isEmpty)
                }
            }
            .confirmationDialog("清空已下载的文件？", isPresented: $showingClear, titleVisibility: .visible) {
                Button("全部删除", role: .destructive) {
                    model.clearSaved { message in
                        if let message { model.lastError = message }
                    }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("会删掉这台设备上的所有下载副本，共 \(formatBytes(totalBytes))。频道里的文件不会被删除。")
            }
            .confirmationDialog(
                pendingDelete.map { "删除“\($0.fileName)”？" } ?? "删除这个文件？",
                isPresented: Binding(
                    get: { pendingDelete != nil },
                    set: { if !$0 { pendingDelete = nil } }
                ),
                titleVisibility: .visible
            ) {
                Button("删除", role: .destructive) {
                    guard let target = pendingDelete else { return }
                    model.deleteSaved(target) { message in
                        if let message { model.lastError = message }
                    }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("只删除本机副本，Telegram 里的文件还在。")
            }
            .sheet(isPresented: Binding(
                get: { previewPath != nil },
                set: { if !$0 { previewPath = nil } }
            )) {
                if let previewPath {
                    QuickLookPreview(url: URL(fileURLWithPath: previewPath))
                        .ignoresSafeArea()
                }
            }
            .onAppear { model.reloadSaved() }
        }
    }

    @ViewBuilder
    private func row(_ file: SavedFile) -> some View {
        Button {
            previewPath = file.localPath
        } label: {
            HStack(spacing: 10) {
                Image(systemName: icon(for: file.fileName))
                    .font(.title3)
                    .foregroundStyle(.secondary)
                    .frame(width: 28)
                VStack(alignment: .leading, spacing: 2) {
                    Text(file.fileName).lineLimit(1)
                    Text("\(formatBytes(file.sizeBytes)) · \(formatTime(file.completedAtSeconds))")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                Spacer()
            }
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button {
                previewPath = file.localPath
            } label: {
                Label("打开", systemImage: "eye")
            }
            Button(role: .destructive) {
                pendingDelete = file
            } label: {
                Label("删除本机副本", systemImage: "trash")
            }
        }
        .swipeActions {
            Button(role: .destructive) {
                pendingDelete = file
            } label: {
                Label("删除", systemImage: "trash")
            }
        }
    }

    private func icon(for name: String) -> String {
        let lower = name.lowercased()
        if lower.hasSuffix(".jpg") || lower.hasSuffix(".jpeg") || lower.hasSuffix(".png") ||
            lower.hasSuffix(".heic") || lower.hasSuffix(".gif") || lower.hasSuffix(".webp") {
            return "photo"
        }
        if lower.hasSuffix(".mov") || lower.hasSuffix(".mp4") || lower.hasSuffix(".m4v") {
            return "video"
        }
        if lower.hasSuffix(".pdf") { return "doc.richtext" }
        if lower.hasSuffix(".zip") || lower.hasSuffix(".7z") || lower.hasSuffix(".rar") { return "archivebox" }
        return "doc"
    }
}
