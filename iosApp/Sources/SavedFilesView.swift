import SwiftUI
import Shared
import AVFoundation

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
                SavedFileThumbnail(file: file)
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

}

/// The little picture beside a saved file: the image itself (or a frame of a video), read from
/// the copy on disk. The glyph is only the fallback for files that have no picture - a PDF
/// still shows a page icon, because asking the system to decode one for a row would cost more
/// than the row is worth.
private struct SavedFileThumbnail: View {
    let file: SavedFile
    @State private var thumbnail: UIImage?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 6)
                .fill(Color.secondary.opacity(0.12))
            if let thumbnail {
                Image(uiImage: thumbnail)
                    .resizable()
                    .scaledToFill()
            } else {
                Image(systemName: glyph)
                    .font(.title3)
                    .foregroundStyle(.secondary)
            }
        }
        .frame(width: 40, height: 40)
        .clipShape(RoundedRectangle(cornerRadius: 6))
        .task(id: file.localPath) {
            thumbnail = await makeThumbnail()
        }
    }

    private var glyph: String {
        let lower = file.fileName.lowercased()
        if lower.hasSuffix(".jpg") || lower.hasSuffix(".jpeg") || lower.hasSuffix(".png") ||
            lower.hasSuffix(".heic") || lower.hasSuffix(".gif") || lower.hasSuffix(".webp") {
            return "photo"
        }
        if lower.hasSuffix(".mov") || lower.hasSuffix(".mp4") || lower.hasSuffix(".m4v") {
            return "video"
        }
        if lower.hasSuffix(".pdf") { return "doc.richtext" }
        if lower.hasSuffix(".zip") || lower.hasSuffix(".7z") || lower.hasSuffix(".rar") {
            return "archivebox"
        }
        return "doc"
    }

    /// Decodes the picture at the size the row shows it, so a 5 MB photo is not held at full
    /// resolution for the life of the list. Videos get the frame at the start of the clip.
    private func makeThumbnail() async -> UIImage? {
        let lower = file.fileName.lowercased()
        let isImage = lower.hasSuffix(".jpg") || lower.hasSuffix(".jpeg") || lower.hasSuffix(".png") ||
            lower.hasSuffix(".heic") || lower.hasSuffix(".gif") || lower.hasSuffix(".webp")
        let isVideo = lower.hasSuffix(".mov") || lower.hasSuffix(".mp4") || lower.hasSuffix(".m4v")
        guard isImage || isVideo else { return nil }
        let url = URL(fileURLWithPath: file.localPath)
        guard FileManager.default.fileExists(atPath: file.localPath) else { return nil }
        if isImage {
            return await Task.detached(priority: .utility) {
                guard let image = UIImage(contentsOfFile: file.localPath) else { return nil }
                return image.preparingThumbnail(of: CGSize(width: 120, height: 120))
            }.value
        }
        let asset = AVURLAsset(url: url)
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 120, height: 120)
        let moment = CMTime(seconds: 0.1, preferredTimescale: 600)
        guard let frame = try? await generator.image(at: moment).image else { return nil }
        return UIImage(cgImage: frame)
    }
}
