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

/// The bottom capsule. Drawn by hand rather than with `TabView` so the selected pill and the
/// floating capsule look the same as the design sheet on iOS 16 as well as later releases.
struct TDTabBar: View {
    @Binding var selection: MainTab

    private let items: [TDTabItem] = [
        TDTabItem(id: .drives, title: "驱动器", symbol: "house.fill"),
        TDTabItem(id: .files, title: "文件", symbol: "folder.fill"),
        TDTabItem(id: .gallery, title: "图库", symbol: "photo.fill"),
        TDTabItem(id: .settings, title: "设置", symbol: "gearshape.fill"),
    ]

    var body: some View {
        HStack(spacing: 4) {
            ForEach(items) { item in
                let active = selection == item.id
                Button {
                    selection = item.id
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
                    .padding(.vertical, 8)
                    .background(
                        RoundedRectangle(cornerRadius: 18, style: .continuous)
                            .fill(active ? TD.primary.opacity(0.10) : Color.clear)
                    )
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(active ? [.isSelected] : [])
            }
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 8)
        .background(
            RoundedRectangle(cornerRadius: 30, style: .continuous)
                .fill(Color.white)
                .shadow(color: TD.ink.opacity(0.10), radius: 18, x: 0, y: 8)
        )
        .padding(.horizontal, 16)
        .padding(.top, 4)
        .padding(.bottom, 2)
        .background(TD.bg.opacity(0.82))
    }
}
