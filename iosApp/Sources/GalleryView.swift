import SwiftUI
import Shared

/// The gallery, matching the desktop tabs: everything, photos, videos - newest first, grouped by the
/// day the file was taken.
///
/// The day grouping happens here rather than in Kotlin because the boundary is the user's calendar's
/// and not UTC's: a photo sent at 23:30 belongs to that evening, and a midnight computed in Kotlin
/// would file it under the next day for half the world.
struct GalleryView: View {
    let drive: DriveSnapshot

    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    @State private var tab = 0
    /// The tile that was tapped; the viewer pages through [files] from there.
    @State private var previewStart: FileSnapshot?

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
            // Same bucket the Android build uses: the manifest's "date taken" (ct), not the day the
            // message happened to be uploaded - a photo from last summer belongs to last summer.
            let stamp = file.createdAtSeconds > 0 ? file.createdAtSeconds : file.dateSeconds
            let day = calendar.startOfDay(for: Date(timeIntervalSince1970: Double(stamp)))
            buckets[day, default: []].append(file)
        }
        return buckets.keys.sorted(by: >).map { day in
            GalleryDay(
                day: day,
                files: (buckets[day] ?? []).sorted {
                    let left = $0.createdAtSeconds > 0 ? $0.createdAtSeconds : $0.dateSeconds
                    let right = $1.createdAtSeconds > 0 ? $1.createdAtSeconds : $1.dateSeconds
                    return left > right
                }
            )
        }
    }

    /// The order the grid shows, flattened: day groups most recent first, and inside a day the
    /// pictures newest first.
    ///
    /// The viewer pages through this list rather than through the raw media list. The two used
    /// to disagree: the raw list is ordered by the day a message arrived, while the grid groups
    /// by the day the picture was taken and sorts each day by that, so a photo taken last summer
    /// and uploaded today sat one place in the grid and paged in quite another. The tile that
    /// was tapped and the page that opens are now always the same item in the same order.
    private var orderedFiles: [FileSnapshot] {
        days.flatMap(\.files)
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
            // The prefetch switch lives on the gallery itself: it is only meaningful here, and a
            // setting buried in Settings is one nobody finds.
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    Toggle(
                        "打开后预加载相邻图片",
                        isOn: Binding(
                            get: { model.prefetchNeighbors },
                            set: { enabled in
                                model.setPrefetchNeighbors(enabled) { message in
                                    if let message { model.lastError = message }
                                }
                            }
                        )
                    )
                } label: {
                    Image(systemName: "slider.horizontal.3")
                }
            }
        }
        .fullScreenCover(isPresented: Binding(
            get: { previewStart != nil },
            set: { if !$0 { previewStart = nil } }
        )) {
            if let start = previewStart {
                // The whole tab is handed over, so a swipe moves to the next picture rather than
                // dead-ending on the one that was tapped.
                MediaPreviewView(files: orderedFiles, start: start)
            }
        }
    }

    /// Hands the tap to the viewer, which pages through [files] from there.
    ///
    /// Resolving the bytes moved into the viewer: it downloads what this device does not have and
    /// opens it when it lands, which the gallery could not do without looking at a tap twice.
    private func open(_ file: FileSnapshot) {
        previewStart = file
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
            // The square is drawn by an empty, flexible shape first: a ZStack that holds a
            // picture takes the picture's own size as its ideal size, so `.aspectRatio(1)` on
            // it produced rectangles that spilled over their neighbours in the grid.
            Color.clear
                .aspectRatio(1, contentMode: .fit)
                .overlay { tile }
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

    /// The picture and whatever sits on top of it, laid out inside the square.
    private var tile: some View {
        ZStack {
                Rectangle()
                    .fill(Color.secondary.opacity(0.12))
                if let thumbnail {
                    Image(uiImage: thumbnail)
                        .resizable()
                        .scaledToFill()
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
    }
}
