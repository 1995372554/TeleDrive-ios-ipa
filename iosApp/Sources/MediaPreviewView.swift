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
    }

    private var current: FileSnapshot? {
        files.indices.contains(index) ? files[index] : nil
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if files.isEmpty {
                Text("这个列表里还没有可以查看的图片或视频。")
                    .font(.footnote)
                    .foregroundStyle(.white.opacity(0.8))
            } else {
                TabView(selection: $index) {
                    ForEach(Array(files.enumerated()), id: \.element.messageId) { offset, file in
                        PreviewPage(
                            file: file,
                            isActive: offset == index,
                            onZoom: { warmNeighbors() }
                        )
                            .tag(offset)
                    }
                }
                .tabViewStyle(.page(indexDisplayMode: .never))
                .ignoresSafeArea()
                chrome
            }
        }
        .statusBarHidden()
        .sheet(isPresented: $showingInfo) {
            if let current {
                NavigationStack {
                    FileDetailView(file: current, thumbnail: nil)
                }
            }
        }
        .onAppear { warmNeighbors() }
        .onChange(of: index) { _ in warmNeighbors() }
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
        }
        .foregroundStyle(.white)
    }
}

/// One page: the picture, or the video playing in place.
private struct PreviewPage: View {
    let file: FileSnapshot
    let isActive: Bool
    /// Called when a pinch starts: the viewer warms the neighbours again, so zooming keeps the
    /// "fetch what is beside the picture" promise of the setting.
    let onZoom: () -> Void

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
            } else if let player {
                VideoPlayer(player: player)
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
        for _ in 0..<150 {
            // A swipe cancels this task; without the check the loop would spin through its
            // remaining rounds, because the swallowed sleep error returns at once.
            if Task.isCancelled { return }
            let outcome: (String?, String?) = await withCheckedContinuation { continuation in
                model.prepareView(file) { path, message in
                    continuation.resume(returning: (path, message))
                }
            }
            if let message = outcome.1 {
                note = message
                return
            }
            if let path = outcome.0 {
                present(path)
                return
            }
            if !startedDownload {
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
        } else if let image = UIImage(contentsOfFile: path) {
            self.image = image
        } else {
            note = "无法显示这个文件。"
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
