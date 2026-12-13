import SwiftUI
import Shared

/// The gallery, matching the desktop tabs: everything, photos, videos - newest first, grouped by the
/// day the file was sent.
///
/// The day grouping happens here rather than in Kotlin because the boundary is the user's calendar's
/// and not UTC's: a photo sent at 23:30 belongs to that evening, and a midnight computed in Kotlin
/// would file it under the next day for half the world.
struct GalleryView: View {
    let drive: DriveSnapshot

    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    @State private var tab = 0
    @State private var previewPath: String?
    /// The decrypted (or already-readable) video handed to the player.
    @State private var playingPath: String?
    /// Tiles whose download was started by a tap and should open themselves when it lands.
    @State private var pendingOpen: Set<String> = []

    private var tabKey: String {
        switch tab {
        case 1: return "photos"
        case 2: return "videos"
        default: return "all"
        }
    }

    private var files: [FileSnapshot] {
        model.galleryFiles(chatId: drive.chatId, tab: tabKey)
    }

    /// One entry per day that has media, most recent day first.
    private var days: [GalleryDay] {
        let calendar = Calendar.current
        var buckets: [Date: [FileSnapshot]] = [:]
        for file in files {
            let day = calendar.startOfDay(for: Date(timeIntervalSince1970: Double(file.dateSeconds)))
            buckets[day, default: []].append(file)
        }
        return buckets.keys.sorted(by: >).map { day in
            GalleryDay(
                day: day,
                files: (buckets[day] ?? []).sorted { $0.dateSeconds > $1.dateSeconds }
            )
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            Picker("内容", selection: $tab) {
                Text("全部").tag(0)
                Text("照片").tag(1)
                Text("视频").tag(2)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, 4)

            if days.isEmpty {
                Spacer()
                Text("这个驱动器里还没有照片或视频。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 32)
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 10, pinnedViews: [.sectionHeaders]) {
                        ForEach(days) { group in
                            Section {
                                LazyVGrid(
                                    columns: [GridItem(.adaptive(minimum: 104), spacing: 2)],
                                    spacing: 2
                                ) {
                                    ForEach(group.files, id: \.messageId) { file in
                                        GalleryTile(file: file) { open(file) }
                                    }
                                }
                            } header: {
                                Text(dayLabel(group.day))
                                    .font(.subheadline.weight(.semibold))
                                    .padding(.horizontal, 16)
                                    .padding(.vertical, 6)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .background(.thinMaterial)
                            }
                        }
                    }
                    .padding(.bottom, 16)
                }
            }
        }
        .navigationTitle("图库")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("完成") { dismiss() }
            }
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
        .sheet(isPresented: Binding(
            get: { playingPath != nil },
            set: { if !$0 { playingPath = nil } }
        )) {
            if let playingPath {
                VideoPlaybackView(url: URL(fileURLWithPath: playingPath))
                    .ignoresSafeArea()
            }
        }
        // A tile that had to download first opens itself once the bytes are readable.
        .onChange(of: downloadsSignature) { _ in
            drainPendingOpen()
        }
    }

    /// Movement and completion across all downloads, as one comparable string.
    private var downloadsSignature: String {
        model.downloads
            .map { "\($0.remoteFileId)/\($0.transferredBytes)/\($0.localPath)/\($0.isCompleted)" }
            .joined(separator: "|")
    }

    /// Opens what this device holds, or starts the download that will let it be opened. The same
    /// rule the file row uses, so a tap means one thing everywhere.
    ///
    /// Videos go to the player rather than to Quick Look: a sealed video had to be decrypted before
    /// anything could read it, and the player is what can actually run the result. Photos keep the
    /// system preview, which can zoom and share.
    private func open(_ file: FileSnapshot) {
        model.prepareView(file) { path, message in
            if let path {
                present(file: file, path: path)
            } else if let message {
                model.report(message)
            } else {
                pendingOpen.insert(file.remoteFileId)
                model.download(file)
            }
        }
    }

    private func present(file: FileSnapshot, path: String) {
        if file.mimeType.lowercased().hasPrefix("video/") || path.lowercased().hasSuffix(".mp4")
            || path.lowercased().hasSuffix(".mov") {
            playingPath = path
        } else {
            previewPath = path
        }
    }

    /// Opens whichever pending tile has finished downloading.
    private func drainPendingOpen() {
        guard !pendingOpen.isEmpty else { return }
        for download in model.downloads where pendingOpen.contains(download.remoteFileId) {
            guard download.isCompleted, !download.localPath.isEmpty else { continue }
            pendingOpen.remove(download.remoteFileId)
            if let file = files.first(where: { $0.remoteFileId == download.remoteFileId }) {
                present(file: file, path: download.localPath)
            } else {
                previewPath = download.localPath
            }
        }
    }

    private func dayLabel(_ day: Date) -> String {
        let calendar = Calendar.current
        if calendar.isDateInToday(day) { return "今天" }
        if calendar.isDateInYesterday(day) { return "昨天" }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        // The year is only worth the width when it is not this one; a wall of "2026年" is noise.
        let sameYear = calendar.component(.year, from: day) == calendar.component(.year, from: Date())
        formatter.dateFormat = sameYear ? "M月d日 EEEE" : "yyyy年M月d日"
        return formatter.string(from: day)
    }
}

/// One day's worth of media.
private struct GalleryDay: Identifiable {
    let day: Date
    let files: [FileSnapshot]

    var id: Date { day }
}

/// One square in the grid: the thumbnail if Telegram has one, the kind's glyph if not.
///
/// A single shared `GalleryTile` type rather than a closure per cell, because each cell owns a
/// thumbnail it must release - holding those in the day struct would keep every image alive for as
/// long as the gallery is open.
private struct GalleryTile: View {
    let file: FileSnapshot
    let action: () -> Void

    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?

    /// The transfer for this tile, when one is running or has stopped with a reason.
    private var download: DownloadSnapshot? {
        model.downloads.first {
            $0.remoteFileId == file.remoteFileId && ($0.isDownloading || $0.isFailed)
        }
    }

    var body: some View {
        Button(action: action) {
            ZStack {
                Rectangle()
                    .fill(Color.secondary.opacity(0.12))
                if let thumbnail {
                    Image(uiImage: thumbnail)
                        .resizable()
                        .scaledToFill()
                        .frame(height: 104)
                        .clipped()
                } else {
                    Image(systemName: mimeSymbol(file.mimeType))
                        .font(.title3)
                        .foregroundStyle(.secondary)
                }
                if file.mimeType.lowercased().hasPrefix("video/") {
                    Image(systemName: "play.circle.fill")
                        .font(.title2)
                        .foregroundStyle(.white.opacity(0.9))
                        .shadow(radius: 2)
                }
                // A tap that started a transfer says so on the tile itself: otherwise the tile looks
                // untouched and the tap reads as ignored.
                if let download {
                    Color.black.opacity(0.45)
                    VStack(spacing: 4) {
                        ProgressView(value: download.fraction)
                            .progressViewStyle(.linear)
                            .tint(.white)
                            .frame(width: 64)
                        Text("\(Int(download.fraction * 100))%")
                            .font(.caption2)
                            .foregroundStyle(.white)
                    }
                }
                if file.locked {
                    VStack {
                        HStack {
                            Spacer()
                            Image(systemName: "lock.fill")
                                .font(.caption2)
                                .foregroundStyle(.white)
                                .padding(4)
                                .background(Color.orange.opacity(0.85))
                                .clipShape(RoundedRectangle(cornerRadius: 4))
                        }
                        Spacer()
                    }
                    .padding(4)
                }
            }
            .frame(height: 104)
            .clipped()
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        // Keyed on the local copy as well as the id: a download finishing republishes the row with
        // a path, and the preview only appears if this task runs again for that change.
        .task(id: "\(file.messageId)|\(file.localPath ?? "")|\(model.previewRevision)") {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            model.thumbnail(for: file) { data in
                guard let data, let image = UIImage(data: data) else { return }
                thumbnail = image
            }
        }
    }
}
