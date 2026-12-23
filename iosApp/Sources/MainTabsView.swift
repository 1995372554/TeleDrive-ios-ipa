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
            if #available(iOS 18.0, *) {
                modernTabs
            } else {
                legacyTabs
            }
        }
        .preferredColorScheme(.light)
    }

    /// iOS 18 and later: the app's own `Tab` entries inside the system `TabView`.
    ///
    /// The bar drawn here is the system's bar. On iOS 26 that is Liquid Glass, and the selection
    /// lens is driven by the system's own gesture: press a tab, drag across the bar, and the
    /// lens follows the finger and lands on the tab you let go over. None of the bar's look or
    /// its interaction is drawn by this app.
    @available(iOS 18.0, *)
    @ViewBuilder
    private var modernTabs: some View {
        if #available(iOS 26.0, *) {
            modernTabView.tabBarMinimizeBehavior(.onScrollDown)
        } else {
            modernTabView
        }
    }

    @available(iOS 18.0, *)
    private var modernTabView: some View {
        TabView(selection: $tab) {
            Tab("驱动器", systemImage: "house.fill", value: MainTab.drives) { drivesTab }
            Tab("文件", systemImage: "folder.fill", value: MainTab.files) { filesTab }
            Tab("图库", systemImage: "photo.fill", value: MainTab.gallery) { galleryTab }
            Tab("设置", systemImage: "gearshape.fill", value: MainTab.settings) { settingsTab }
        }
    }

    /// iOS 16 and 17 have no `Tab` builder. `tabItem` puts the same four destinations on the
    /// system bar there, without the behaviours newer releases add.
    private var legacyTabs: some View {
        TabView(selection: $tab) {
            drivesTab
                .tabItem { Label("驱动器", systemImage: "house.fill") }
                .tag(MainTab.drives)
            filesTab
                .tabItem { Label("文件", systemImage: "folder.fill") }
                .tag(MainTab.files)
            galleryTab
                .tabItem { Label("图库", systemImage: "photo.fill") }
                .tag(MainTab.gallery)
            settingsTab
                .tabItem { Label("设置", systemImage: "gearshape.fill") }
                .tag(MainTab.settings)
        }
    }

    private var drivesTab: some View {
        NavigationStack {
            DrivesView(
                onOpenSettings: { tab = .settings },
                onOpenFiles: { tab = .files },
                onOpenGallery: { tab = .gallery }
            )
        }
    }

    private var filesTab: some View { NavigationStack { filesRoot } }

    private var galleryTab: some View { NavigationStack { galleryRoot } }

    private var settingsTab: some View { NavigationStack { SettingsHubView() } }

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
