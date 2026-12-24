import AVKit
import Shared
import SwiftUI

/// Full-screen viewer for the media in a list, opened at the item that was tapped.
///
/// The point is that a photo is not a file with properties: it is one picture among the ones
/// beside it, and looking at them means swiping. So this takes the whole list and a starting
/// point, not a single file - and the properties live behind the info button, because nobody
/// opens a video to read its byte count.
struct MediaPreviewView: View {
    /// The media to page through, in the order the list showed it.
    let files: [FileSnapshot]

    @State private var index: Int
    /// The page the horizontal scroller rests on (iOS 17+). Kept in step with `index`.
    @State private var scrolledIndex: Int?
    @State private var showingInfo = false
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var model: AppModel

    /// [start] is the tapped row; the pages are only the media, so its position is looked up
    /// rather than passed, which keeps the caller from having to compute an index into a list it
    /// merely displayed.
    init(files: [FileSnapshot], start: FileSnapshot?) {
        let media = files.filter { $0.wantsThumbnail }
        self.files = media
        let position = media.firstIndex { $0.messageId == start?.messageId } ?? 0
        _index = State(initialValue: position)
        _scrolledIndex = State(initialValue: position)
    }

    private var current: FileSnapshot? {
        files.indices.contains(index) ? files[index] : nil
    }

    /// Height the pages keep clear at the bottom: the filmstrip's own box plus its padding, so a
    /// tall picture is never painted under the strip. Zero when there is no strip (one picture).
    private var filmstripInset: CGFloat {
        files.count > 1 ? FilmTile.side + 8 + 6 : 0
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if files.isEmpty {
                Text("这个列表里还没有可以查看的图片或视频。")
                    .font(.footnote)
                    .foregroundStyle(.white.opacity(0.8))
            } else {
                pager
                chrome
            }
        }
        .statusBarHidden()
        .sheet(isPresented: $showingInfo) {
            if let current {
                PreviewInfoSheet(file: current)
            }
        }
        .onAppear { warmNeighbors() }
        .onChange(of: index) { _ in warmNeighbors() }
    }

    /// The pages, side by side in one horizontal scroller.
    ///
    /// iOS 17's paged `ScrollView` is the system's own paging: the page follows the finger from
    /// the first pixel, rubber-bands at the ends and settles with the system's deceleration
    /// curve. The paged `TabView` it replaces (kept for iOS 16) is a scroll view underneath too,
    /// but it reorders the transaction around the page change and builds a neighbour page only
    /// as the swipe reaches it, which is what made a fast swipe drop frames.
    ///
    /// Every page is exactly the size of the viewer, so a page boundary and a scroll boundary
    /// coincide - paging never has to guess a page width.
    @ViewBuilder
    private var pager: some View {
        if #available(iOS 18.0, *) {
            // View-aligned, one page per gesture: `.paging` keeps the fling's momentum and can
            // carry the scroller past several pages, which is what made the viewer land a photo or
            // two away from where the swipe started. `alwaysByOne` clamps every gesture to the
            // neighbour it heads for (iOS 18+).
            GeometryReader { proxy in
                pagerContent(proxy)
                    .scrollTargetBehavior(.viewAligned(limitBehavior: .alwaysByOne))
            }
            .ignoresSafeArea()
        } else if #available(iOS 17.0, *) {
            GeometryReader { proxy in
                pagerContent(proxy)
                    .scrollTargetBehavior(.viewAligned)
            }
            .ignoresSafeArea()
        } else {
            TabView(selection: $index) {
                ForEach(Array(files.enumerated()), id: \.element.messageId) { offset, file in
                    PreviewPage(
                        file: file,
                        isActive: offset == index,
                        onZoom: { warmNeighbors() },
                        bottomInset: filmstripInset
                    )
                    .tag(offset)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
            .ignoresSafeArea()
        }
    }

    @available(iOS 17.0, *)
    private func pagerContent(_ proxy: GeometryProxy) -> some View {
        ScrollView(.horizontal) {
            LazyHStack(spacing: 0) {
                ForEach(Array(files.enumerated()), id: \.element.messageId) { offset, file in
                    PreviewPage(
                        file: file,
                        isActive: offset == index,
                        onZoom: { warmNeighbors() },
                        bottomInset: filmstripInset
                    )
                    .frame(width: proxy.size.width, height: proxy.size.height)
                    .id(offset)
                }
            }
            .scrollTargetLayout()
        }
        .scrollPosition(id: $scrolledIndex, anchor: .center)
        .scrollIndicators(.hidden)
        .onChange(of: scrolledIndex) { position in
            if let position, position != index {
                index = position
            }
        }
    }

    /// Fetches the picture either side of the one on screen.
    ///
    /// The pages of a paged TabView are built lazily, so the neighbour's own task starts only when
    /// the swipe reaches that page - which is why the first open fetched nothing and a swipe only
    /// fetched the pages beside the new one. Warming here, on open and on every change of page,
    /// makes the two neighbours arrive before they are looked at. Exactly one on each side: the
    /// rest of the list is not what comes next, and fetching a whole row is traffic nobody asked
    /// for. Videos are left out: warming one would download the whole file for a page the user may
    /// never open. Turning the switch off leaves only the page on screen.
    private func warmNeighbors() {
        guard model.prefetchNeighbors else { return }
        for offset in [-1, 1] {
            let position = index + offset
            guard files.indices.contains(position) else { continue }
            let neighbour = files[position]
            guard !neighbour.mimeType.lowercased().hasPrefix("video/") else { continue }
            model.warmPreview(neighbour)
        }
    }

    /// Close, what this is, and how to find out more. Kept as an overlay rather than a navigation
    /// bar so the picture is not boxed in by a title.
    private var chrome: some View {
        VStack {
            HStack(spacing: 16) {
                Button {
                    dismiss()
                } label: {
                    Image(systemName: "xmark").font(.headline)
                }
                Spacer()
                VStack(spacing: 2) {
                    Text(current?.fileName ?? "")
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(1)
                    Text("\(index + 1) / \(files.count)")
                        .font(.caption2)
                        .foregroundStyle(.white.opacity(0.7))
                }
                Spacer()
                Button {
                    showingInfo = true
                } label: {
                    Image(systemName: "info.circle").font(.headline)
                }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 10)
            .background(.black.opacity(0.35))
            Spacer()
            if files.count > 1 {
                filmstrip
            }
        }
        .foregroundStyle(.white)
    }

    /// The strip of the whole list, scrolling sideways.
    ///
    /// It used to show only the five pictures around the one on screen, which meant the strip
    /// could not be dragged and the picture on screen was always the middle square. Now it is
    /// the whole list in a scroller: the current square is kept centred as the pages change, and
    /// tapping a square jumps there.
    private var filmstrip: some View {
        GeometryReader { strip in
            ScrollViewReader { reader in
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHStack(spacing: 8) {
                        ForEach(Array(files.enumerated()), id: \.element.messageId) { position, file in
                            Button {
                                jump(to: position)
                            } label: {
                                FilmTile(file: file, current: position == index)
                            }
                            .buttonStyle(.plain)
                            .id(position)
                        }
                    }
                    // Half the leftover width on each side so the first and the last square can
                    // still rest in the middle: without it the ends stop short and "centred"
                    // would only be true for the middle of a long list.
                    .padding(.horizontal, max(16, (strip.size.width - FilmTile.side) / 2))
                    .padding(.vertical, 4)
                }
                .onChange(of: index) { position in
                    withAnimation(.easeOut(duration: 0.25)) {
                        reader.scrollTo(position, anchor: .center)
                    }
                }
                .onAppear {
                    // After the first layout pass: before it the lazy row has no frames to scroll to.
                    DispatchQueue.main.async {
                        reader.scrollTo(index, anchor: .center)
                    }
                }
            }
        }
        // The strip must report its own height. A horizontal ScrollView inside the chrome VStack
        // otherwise claims every spare point: it grew to half the screen (the squares ended up in
        // the middle) and, as it sat above the pager in the ZStack, it swallowed the swipe the
        // pages were meant to receive. Fixed height = squares stay at the bottom and the rest
        // of the screen belongs to the pager again.
        .frame(height: FilmTile.side + 8)
        .padding(.bottom, 6)
    }

    /// Moves the pager to a page chosen from the strip (or with the keyboard on a Mac).
    private func jump(to position: Int) {
        guard files.indices.contains(position), position != index else { return }
        index = position
        if #available(iOS 17.0, *) {
            withAnimation(.easeOut(duration: 0.22)) {
                scrolledIndex = position
            }
        }
    }
}

/// One page: the picture, or the video playing in place.
private struct PreviewPage: View {
    let file: FileSnapshot
    let isActive: Bool
    /// Called when a pinch starts: the viewer warms the neighbours again, so zooming keeps the
    /// "fetch what is beside the picture" promise of the setting.
    let onZoom: () -> Void
    /// Kept clear at the bottom so the filmstrip (an overlay) does not cover the page's own media.
    let bottomInset: CGFloat

    @EnvironmentObject private var model: AppModel
    @State private var image: UIImage?
    @State private var player: AVPlayer?
    @State private var note: String?
    @State private var startedDownload = false

    private var isVideo: Bool {
        file.mimeType.lowercased().hasPrefix("video/")
    }

    /// Changes when the page starts or stops being the one on screen.
    ///
    /// The task is keyed on this rather than the file id so swiping to a page starts its load.
    private var loadKey: String {
        "\(file.messageId)/\(isActive)"
    }

    var body: some View {
        ZStack {
            Color.black
            if let image {
                ZoomableImage(image: image, onZoom: onZoom)
                    .padding(.bottom, bottomInset)
            } else if let player {
                VideoPlayer(player: player)
                    .padding(.bottom, bottomInset)
            } else if let note {
                VStack(spacing: 10) {
                    Image(systemName: "arrow.down.circle")
                        .font(.title2)
                    Text(note)
                        .font(.footnote)
                        .multilineTextAlignment(.center)
                }
                .foregroundStyle(.white.opacity(0.85))
                .padding(.horizontal, 40)
            } else {
                ProgressView().tint(.white)
            }
        }
        .task(id: loadKey) {
            // Only the page on screen fetches for itself; its neighbours are started by
            // MediaPreviewView.warmNeighbors, because a paged TabView does not build a neighbour's
            // page until the swipe reaches it.
            guard isActive else { return }
            await resolve()
        }
        .onChange(of: isActive) { active in
            // Only the page being looked at makes noise: two players running at once would keep
            // audio going after a swipe.
            if active {
                player?.play()
            } else {
                player?.pause()
            }
        }
    }

    /// Waits for a readable copy, fetching one when this device has none.
    ///
    /// The facade answers with a path only once the bytes are here and unsealed, so "nothing yet"
    /// means the video was never downloaded - which is exactly the case a viewer should handle by
    /// downloading it, not by showing an error.
    private func resolve() async {
        for round in 0..<300 {
            // A swipe cancels this task; without the check the loop would spin through its
            // remaining rounds, because the swallowed sleep error returns at once.
            if Task.isCancelled { return }
            let outcome: (String?, String?) = await withCheckedContinuation { continuation in
                model.prepareView(file) { path, message in
                    continuation.resume(returning: (path, message))
                }
            }
            // "already downloading" is not a failure for this page - the transfer was started by
            // another page or an earlier attempt and is still running. Keep watching for the copy
            // instead of stopping on a message that means "wait".
            if let message = outcome.1, message != "already downloading" {
                note = message
                return
            }
            if let path = outcome.0 {
                present(path)
                return
            }
            // A failed transfer is usually a slow answer from TDLib, not a missing file, so it is
            // worth another attempt on its own. After a reported failure, try again every ten
            // rounds: fast enough to recover, slow enough to keep one stubborn photo from turning
            // into a request storm.
            let failed = model.downloads.first { $0.remoteFileId == file.remoteFileId }?.isFailed == true
            if !startedDownload || (failed && round % 10 == 0) {
                startedDownload = true
                note = "正在下载…"
                model.download(file)
            }
            try? await Task.sleep(nanoseconds: 700_000_000)
        }
        note = "下载没有完成，请稍后重试。"
    }

    private func present(_ path: String) {
        if isVideo {
            let player = AVPlayer(url: URL(fileURLWithPath: path))
            self.player = player
            if isActive {
                player.play()
            }
        } else {
            // Decoding a full-size photo took long enough to be felt as a hitch on the swipe that
            // brought the page in. Decode it off the main thread and hand back a display-ready
            // image, so the frame that swaps it in has nothing left to do but draw.
            Task.detached(priority: .userInitiated) {
                let decoded = UIImage(contentsOfFile: path)?.preparingForDisplay()
                    ?? UIImage(contentsOfFile: path)
                await MainActor.run {
                    if let decoded {
                        self.image = decoded
                    } else {
                        self.note = "无法显示这个文件。"
                    }
                }
            }
        }
    }
}

/// A picture that can be pinched and double-tapped, sized to the screen.
private struct ZoomableImage: View {
    let image: UIImage
    /// Called once when a pinch begins, and on a double tap.
    var onZoom: () -> Void = {}

    @State private var zoom: CGFloat = 1
    @State private var settled: CGFloat = 1
    @State private var pinching = false

    var body: some View {
        GeometryReader { proxy in
            Image(uiImage: image)
                .resizable()
                .aspectRatio(contentMode: .fit)
                .frame(width: proxy.size.width, height: proxy.size.height)
                .scaleEffect(zoom)
                .gesture(
                    MagnificationGesture()
                        .onChanged { value in
                            if !pinching {
                                pinching = true
                                onZoom()
                            }
                            zoom = max(1, settled * value)
                        }
                        .onEnded { _ in
                            pinching = false
                            settled = zoom
                        }
                )
                .onTapGesture(count: 2) {
                    onZoom()
                    withAnimation(.easeOut(duration: 0.2)) {
                        zoom = zoom > 1 ? 1 : 2.2
                        settled = zoom
                    }
                }
        }
    }
}

/// One square of the filmstrip: the thumbnail when Telegram gave us one, a glyph otherwise.
private struct FilmTile: View {
    /// One side of a square, in points. The strip sizes itself from this, so the two cannot
    /// drift apart when the design is tuned.
    static let side: CGFloat = 52

    let file: FileSnapshot
    let current: Bool

    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(Color.white.opacity(0.14))
            if let thumbnail {
                Image(uiImage: thumbnail)
                    .resizable()
                    .scaledToFill()
            } else {
                Image(systemName: "photo")
                    .font(.system(size: 13))
                    .foregroundStyle(.white.opacity(0.6))
            }
        }
        .frame(width: Self.side, height: Self.side)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(current ? Color.white : Color.clear, lineWidth: 2)
        )
        .opacity(current ? 1 : 0.72)
        .task(id: "\(file.messageId)|\(model.previewRevision)") {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            model.thumbnail(for: file) { data in
                if let data, let image = UIImage(data: data) {
                    thumbnail = image
                }
            }
        }
    }
}

/// What the mock's info sheet shows: how the file is stored, where, and what can be done to it.
///
/// Read-only facts first, then the actions - the same order the mock drew, and the same reason:
/// the buttons act on the file the sheet is about, whose name is the title above them.
private struct PreviewInfoSheet: View {
    let file: FileSnapshot

    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var renaming = false
    @State private var newName = ""
    @State private var note: String?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    row("名称", file.fileName)
                    row("类型", typeText)
                    if file.width > 0 && file.height > 0 {
                        row("尺寸", "\(file.width) × \(file.height)")
                    }
                    if file.durationSeconds > 0 {
                        row("时长", durationText)
                    }
                    row("拍摄时间", takenText)
                    row("加入时间", addedText)
                    row("大小", sizeText)
                    row("存放方式", storageText)
                    row("所在目录", directoryText)
                    row("预取", model.prefetchNeighbors ? "仅缓存相邻两张" : "关闭")
                }
                Section {
                    Button {
                        model.download(file)
                        note = "已开始保存原图"
                    } label: {
                        Label("保存原图", systemImage: "arrow.down.circle")
                    }
                    if let localPath {
                        ShareLink(item: URL(fileURLWithPath: localPath)) {
                            Label("分享", systemImage: "square.and.arrow.up")
                        }
                    } else {
                        Button {
                            model.download(file)
                            note = "下载完成后才能分享，已开始下载"
                        } label: {
                            Label("分享", systemImage: "square.and.arrow.up")
                        }
                    }
                    Button {
                        newName = file.fileName
                        renaming = true
                    } label: {
                        Label("重命名", systemImage: "pencil")
                    }
                    Button(role: .destructive) {
                        model.moveToTrash(chatId: file.chatId, messageIds: [file.messageId]) { message in
                            if let message { note = message } else { dismiss() }
                        }
                    } label: {
                        Label("移入回收站", systemImage: "trash")
                    }
                } footer: {
                    if let note {
                        Text(note)
                    }
                }
            }
            .navigationTitle(file.fileName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .alert("重命名", isPresented: $renaming) {
                TextField("文件名", text: $newName)
                Button("保存") { commitRename() }
                Button("取消", role: .cancel) {}
            } message: {
                Text("重命名会改掉驱动器里这条记录的名字。")
            }
        }
    }

    private func row(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top) {
            Text(label)
                .foregroundStyle(.secondary)
                .frame(width: 68, alignment: .leading)
            Text(value)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .font(.subheadline)
    }

    private var typeText: String {
        if !file.mimeType.isEmpty { return file.mimeType }
        let ext = (file.fileName as NSString).pathExtension
        return ext.isEmpty ? "未知" : ext.uppercased()
    }

    private var durationText: String {
        let total = Int(file.durationSeconds)
        return String(format: "%d:%02d", total / 60, total % 60)
    }

    /// The date the picture was taken: the manifest's "date taken", same as the gallery bucket.
    private var takenText: String {
        let seconds = file.createdAtSeconds > 0 ? file.createdAtSeconds : file.dateSeconds
        return Self.dateFormatter.string(from: Date(timeIntervalSince1970: Double(seconds)))
    }

    private var addedText: String {
        Self.dateFormatter.string(from: Date(timeIntervalSince1970: Double(file.dateSeconds)))
    }

    private static let dateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy年M月d日 HH:mm"
        return formatter
    }()

    private var sizeText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: file.sizeBytes)
    }

    private var storageText: String {
        if file.encrypted {
            return file.locked ? "TDE1 封条 · 本机缺少密钥" : "TDE1 封条 · AES-GCM"
        }
        return "原样存放"
    }

    private var directoryText: String {
        let trimmed = file.folderPath.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard !trimmed.isEmpty else { return "驱动器根目录" }
        return trimmed.replacingOccurrences(of: "/", with: " › ")
    }

    /// Where a readable copy already sits, from this launch's downloads or an earlier one.
    private var localPath: String? {
        if let path = file.localPath, !path.isEmpty, FileManager.default.fileExists(atPath: path) {
            return path
        }
        return model.downloads.first {
            $0.remoteFileId == file.remoteFileId && $0.isCompleted && !$0.localPath.isEmpty
        }?.localPath
    }

    private func commitRename() {
        let name = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, name != file.fileName else { return }
        model.renameFile(chatId: file.chatId, messageId: file.messageId, name: name) { message in
            if let message {
                note = message
            } else {
                dismiss()
            }
        }
    }
}
