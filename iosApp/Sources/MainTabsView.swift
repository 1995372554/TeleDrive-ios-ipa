import SwiftUI
import Shared

/// The four top-level destinations. Each keeps its own navigation stack so a pushed screen
/// stays put while the user hops to another tab and back.
enum MainTab: Hashable {
    case drives
    case files
    case gallery
    case settings
}

struct MainTabsView: View {
    @EnvironmentObject private var model: AppModel
    @State private var tab: MainTab = .drives

    /// The files and gallery tabs show the first drive, matching the "当前" drive on the home tab.
    private var activeDrive: DriveSnapshot? { model.drives.first }

    var body: some View {
        Group {
            switch tab {
            case .drives:
                NavigationStack {
                    DrivesView(
                        onOpenSettings: { tab = .settings },
                        onOpenFiles: { tab = .files },
                        onOpenGallery: { tab = .gallery }
                    )
                }
            case .files:
                NavigationStack { filesRoot }
            case .gallery:
                NavigationStack { galleryRoot }
            case .settings:
                NavigationStack { SettingsHubView() }
            }
        }
        .background(TD.bg.ignoresSafeArea())
        .safeAreaInset(edge: .bottom, spacing: 0) {
            TDTabBar(selection: $tab)
        }
        .preferredColorScheme(.light)
    }

    @ViewBuilder
    private var filesRoot: some View {
        if let drive = activeDrive {
            FilesView(drive: drive)
                .id(drive.chatId)
        } else {
            EmptyDriveTab(title: "还没有驱动器", message: "回到「驱动器」标签，创建一个或在其他设备上创建的驱动器会自动出现。")
        }
    }

    @ViewBuilder
    private var galleryRoot: some View {
        if let drive = activeDrive {
            GalleryView(drive: drive)
                .id(drive.chatId)
        } else {
            EmptyDriveTab(title: "还没有可以浏览的图库", message: "图库来自驱动器里的照片和视频。先连接一个驱动器。")
        }
    }
}

struct EmptyDriveTab: View {
    let title: String
    let message: String

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title)
                .font(.system(size: 20, weight: .bold))
                .foregroundStyle(TD.text)
            Text(message)
                .font(.system(size: 13))
                .foregroundStyle(TD.muted)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .padding(20)
        .background(TD.bg.ignoresSafeArea())
    }
}

private struct TDTabItem: Identifiable {
    let id: MainTab
    let title: String
    let symbol: String
}

/// The bottom capsule.
///
/// On iOS 26 the bar and the selection lens are two pieces of Liquid Glass inside one
/// `GlassEffectContainer`: the lens really is glass riding over the bar's glass, refracting what
/// is behind the bar and merging with it while it moves - the effect the design sheet asked for.
/// Earlier releases draw the same capsule from a translucent white surface.
///
/// The lens can be scrubbed: touching the bar and dragging moves it 1:1 with the finger, the tab
/// nearest to it lights up, and letting go snaps it to that tab and switches. Tapping a tab does
/// the same without a drag. Either way the lens settles with a spring, so it squeezes in and
/// relaxes like the glass in the mock.
struct TDTabBar: View {
    @Binding var selection: MainTab

    private let items: [TDTabItem] = [
        TDTabItem(id: .drives, title: "驱动器", symbol: "house.fill"),
        TDTabItem(id: .files, title: "文件", symbol: "folder.fill"),
        TDTabItem(id: .gallery, title: "图库", symbol: "photo.fill"),
        TDTabItem(id: .settings, title: "设置", symbol: "gearshape.fill"),
    ]

    /// A touch on the bar: the tab the lens started from, how far it has moved (points, already
    /// clamped to the track), the tab it is nearest to now, and whether this is a drag or a press.
    private struct DockDrag {
        var from: Int
        var offset: CGFloat
        var hover: Int
        var moved: Bool
    }

    @State private var drag: DockDrag?

    private let height: CGFloat = 64
    private let inset: CGFloat = 6

    var body: some View {
        GeometryReader { proxy in
            let itemWidth = max(1, (proxy.size.width - inset * 2) / CGFloat(items.count))
            let activeIndex = items.firstIndex { $0.id == selection } ?? 0
            let visualIndex = drag?.hover ?? activeIndex

            inGlassContainer {
                ZStack(alignment: .leading) {
                    dockBackground
                    lens(width: itemWidth)
                        .offset(x: lensX(itemWidth: itemWidth, activeIndex: activeIndex))
                    tabRow(visualIndex: visualIndex)
                        .padding(inset)
                }
                .contentShape(Rectangle())
                .highPriorityGesture(scrub(itemWidth: itemWidth, activeIndex: activeIndex))
            }
        }
        .frame(height: height)
        .padding(.horizontal, 16)
        .padding(.top, 4)
        .padding(.bottom, 2)
    }

    /// Where the lens sits: on the active tab, or wherever the finger has taken it.
    private func lensX(itemWidth: CGFloat, activeIndex: Int) -> CGFloat {
        if let drag {
            let raw = itemWidth * CGFloat(drag.from) + drag.offset
            return inset + min(max(raw, 0), itemWidth * CGFloat(items.count - 1))
        }
        return inset + itemWidth * CGFloat(activeIndex)
    }

    /// On iOS 26 the glass pieces share one container so they can merge and split. Earlier iOS
    /// has no such grouping; the views are laid out exactly the same way.
    @ViewBuilder
    private func inGlassContainer<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        if #available(iOS 26.0, *) {
            GlassEffectContainer(spacing: 10) { content() }
        } else {
            content()
        }
    }

    @ViewBuilder
    private var dockBackground: some View {
        if #available(iOS 26.0, *) {
            Color.clear
                .frame(maxWidth: .infinity)
                .frame(height: height)
                .glassEffect(.regular.interactive(), in: Capsule())
        } else {
            Capsule()
                .fill(Color.white)
                .shadow(color: TD.ink.opacity(0.10), radius: 18, x: 0, y: 8)
        }
    }

    @ViewBuilder
    private func lens(width: CGFloat) -> some View {
        if #available(iOS 26.0, *) {
            Color.clear
                .frame(width: width, height: height - inset * 2)
                .glassEffect(.regular.tint(TD.primary.opacity(0.45)).interactive(), in: Capsule())
        } else {
            Capsule()
                .fill(TD.primary.opacity(0.10))
                .frame(width: width, height: height - inset * 2)
        }
    }

    private func tabRow(visualIndex: Int) -> some View {
        HStack(spacing: 0) {
            ForEach(items) { item in
                let active = item.id == items[visualIndex].id
                Button {
                    withAnimation(.spring(response: 0.34, dampingFraction: 0.74)) {
                        if selection != item.id { selection = item.id }
                    }
                } label: {
                    VStack(spacing: 2) {
                        Image(systemName: item.symbol)
                            .font(.system(size: 17, weight: active ? .semibold : .regular))
                            .frame(height: 20)
                        Text(item.title)
                            .font(.system(size: 10, weight: active ? .semibold : .medium))
                    }
                    .foregroundStyle(active ? TD.primary : TD.muted)
                    .frame(maxWidth: .infinity)
                    .frame(height: height - inset * 2)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(active ? [.isSelected] : [])
            }
        }
    }

    /// The tab under a point on the bar.
    private func tabIndex(at x: CGFloat, itemWidth: CGFloat) -> Int {
        let raw = Int(((x - inset) / itemWidth).rounded(.down))
        return min(max(raw, 0), items.count - 1)
    }

    /// Touch-down, drag, lift - the same gesture whether it ends as a tap or a scrub.
    ///
    /// It starts at distance 0 and is given priority over the tab buttons: the lens has to move
    /// from the first pixel of the drag and a tap has to pick the tab under the finger, so both
    /// are handled here rather than letting a button's own press tracking compete with the drag.
    private func scrub(itemWidth: CGFloat, activeIndex: Int) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { value in
                let from = drag?.from ?? activeIndex
                let dx = value.translation.width
                if (drag?.moved ?? false) || abs(dx) > 6 {
                    let track = itemWidth * CGFloat(items.count - 1)
                    let clamped = min(max(itemWidth * CGFloat(from) + dx, 0), track)
                    let hover = Int((clamped / itemWidth).rounded())
                    drag = DockDrag(
                        from: from,
                        offset: clamped - itemWidth * CGFloat(from),
                        hover: min(max(hover, 0), items.count - 1),
                        moved: true
                    )
                } else {
                    drag = DockDrag(
                        from: from,
                        offset: 0,
                        hover: tabIndex(at: value.startLocation.x, itemWidth: itemWidth),
                        moved: false
                    )
                }
            }
            .onEnded { _ in
                guard let finished = drag else { return }
                let target = items[finished.hover].id
                withAnimation(.spring(response: 0.34, dampingFraction: 0.74)) {
                    drag = nil
                    if selection != target { selection = target }
                }
            }
    }
}
