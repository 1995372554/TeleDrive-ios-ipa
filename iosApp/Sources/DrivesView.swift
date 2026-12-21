import SwiftUI
import Shared
import UIKit
import PhotosUI

struct DrivesView: View {
    @EnvironmentObject private var model: AppModel
    /// Tab switches owned by `MainTabsView`. Left nil, the screen falls back to its own sheets.
    var onOpenSettings: (() -> Void)? = nil
    var onOpenFiles: (() -> Void)? = nil
    var onOpenGallery: (() -> Void)? = nil

    @State private var creating = false
    @State private var name = ""
    @State private var showingSettings = false
    @State private var showingUploads = false
    @State private var showingSaved = false
    /// The drive being renamed, held as a value so the alert can be dismissed without clearing it.
    @State private var renameTarget: DriveSnapshot?
    @State private var renameText = ""
    /// Deleting a drive removes a channel, so it goes through a confirmation rather than the
    /// swipe alone. A swipe is easy to start by accident while scrolling.
    @State private var pendingDelete: DriveSnapshot?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 22) {
                brandBar
                TDTitle(text: "驱动器", lede: ledeText)
                ledgerCard
                driveSection
                recentSection
                quickSection
                Text("版本 " + Bundle.main.versionString)
                    .font(.system(size: 11))
                    .foregroundStyle(TD.muted.opacity(0.8))
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.top, 2)
            }
            .padding(.horizontal, 20)
            .padding(.top, 6)
            .padding(.bottom, 28)
        }
        .background(TD.bg.ignoresSafeArea())
        .navigationBarHidden(true)
        .refreshable { model.recountDrives() }
        .sheet(isPresented: $showingSettings) {
            EncryptionSettingsView()
        }
        .sheet(isPresented: $showingUploads) {
            UploadsView()
        }
        .sheet(isPresented: $showingSaved) {
            SavedFilesView()
        }
        .alert("新建驱动器", isPresented: $creating) {
            TextField("名称", text: $name)
            Button("创建") {
                model.createDrive(name) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        }
        .alert("重命名驱动器", isPresented: Binding(
            get: { renameTarget != nil },
            set: { if !$0 { renameTarget = nil } }
        )) {
            TextField("名称", text: $renameText)
            Button("保存") {
                guard let target = renameTarget else { return }
                model.renameDrive(target.chatId, to: renameText) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("重命名会改掉 Telegram 频道的标题，其他设备上也会同步。")
        }
        .confirmationDialog(
            deleteTitle,
            isPresented: Binding(
                get: { pendingDelete != nil },
                set: { if !$0 { pendingDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("删除", role: .destructive) {
                guard let target = pendingDelete else { return }
                model.deleteDrive(target.chatId) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("这会把整个 Telegram 频道删掉，里面的文件在其他设备上也会消失。")
        }
        .task {
            model.refreshDrives()
            model.reloadSaved()
            model.reloadUploadHistory()
            model.reloadSettings()
        }
        .task(id: model.drives.map { $0.chatId }) {
            // The recent strip reads whatever page each drive has cached on this device; asking
            // for the first page serves the cache at once and refreshes it in the background.
            for drive in model.drives {
                model.loadFiles(chatId: drive.chatId, fromMessageId: 0)
            }
        }
    }

    private var deleteTitle: String {
        guard let drive = pendingDelete else { return "删除驱动器？" }
        return "删除“\(drive.title)”？"
    }

    // MARK: - Derived state

    private var totalFiles: Int {
        model.drives.reduce(0) { $0 + Int($1.documentCount) }
    }

    private var activeDrive: DriveSnapshot? { model.drives.first }

    private var keyBackedUp: Bool { model.settings?.keyBackupCreated ?? false }

    private var ledeText: String {
        if model.drives.isEmpty {
            return "先连接一个频道。TeleDrive 把你的文件放在你自己的 Telegram 里。"
        }
        return "\(model.drives.count) 个驱动器，\(totalFiles) 个文件正放在你的 Telegram 里。"
    }

    // MARK: - Pieces

    private var brandBar: some View {
        HStack(spacing: 9) {
            TDBrandMark()
            Text("TeleDrive")
                .font(.system(size: 18, weight: .bold))
                .foregroundStyle(TD.text)
            Spacer()
            Button {
                if let onOpenSettings {
                    onOpenSettings()
                } else {
                    model.reloadSettings()
                    showingSettings = true
                }
            } label: {
                ZStack {
                    Circle().fill(TD.primary).frame(width: 36, height: 36)
                    Text("T")
                        .font(.system(size: 15, weight: .bold))
                        .foregroundStyle(.white)
                }
            }
            .buttonStyle(.plain)
            .accessibilityLabel("设置")
        }
    }

    private var ledgerCard: some View {
        HStack(alignment: .center, spacing: 14) {
            VStack(alignment: .leading, spacing: 5) {
                Text("全部文件")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(TD.onInkMuted)
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text("\(totalFiles)")
                        .font(.system(size: 40, weight: .bold, design: .rounded))
                        .foregroundStyle(TD.onInk)
                    Text("个文件")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(TD.onInkMuted)
                }
                Text("分布在 \(model.drives.count) 个驱动器里")
                    .font(.system(size: 12))
                    .foregroundStyle(TD.onInkMuted)
                HStack(spacing: 5) {
                    Circle()
                        .fill(model.connection?.connected == true
                              ? Color(hex: 0x7BE0A5)
                              : Color(hex: 0xFFD166))
                        .frame(width: 6, height: 6)
                    Text(model.connection?.label ?? "连接状态未知")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(TD.onInkMuted)
                }
                .padding(.top, 2)
                .accessibilityElement(children: .combine)
            }
            Spacer(minLength: 6)
            ZStack {
                Circle()
                    .stroke(Color.white.opacity(0.16), lineWidth: 6)
                    .frame(width: 64, height: 64)
                Circle()
                    .trim(from: 0, to: keyBackedUp ? 0.72 : 0.18)
                    .stroke(
                        keyBackedUp ? Color(hex: 0x8FD3FF) : Color.white.opacity(0.5),
                        style: StrokeStyle(lineWidth: 6, lineCap: .round)
                    )
                    .rotationEffect(.degrees(-90))
                    .frame(width: 64, height: 64)
                Text(keyBackedUp ? "已备份" : "未备份")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(TD.onInk)
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(keyBackedUp ? "密钥已备份" : "密钥还没有备份")
        }
        .padding(18)
        .background(TD.ledgerGradient, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
        .shadow(color: TD.ink.opacity(0.18), radius: 18, x: 0, y: 10)
    }

    private var driveSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "我的驱动器", actionTitle: "全部文件", action: onOpenFiles)
            if model.drives.isEmpty {
                Text("还没有驱动器。驱动器是 TeleDrive 用来存放文件的 Telegram 频道。")
                    .font(.system(size: 13))
                    .foregroundStyle(TD.muted)
                    .padding(.vertical, 6)
            } else {
                ForEach(model.drives, id: \.chatId) { drive in
                    driveCard(drive)
                }
            }
            newDriveCard
        }
    }

    @ViewBuilder
    private func driveCard(_ drive: DriveSnapshot) -> some View {
        NavigationLink {
            FilesView(drive: drive)
        } label: {
            HStack(spacing: 12) {
                DriveCover(photoPath: drive.photoPath, title: drive.title)
                    .frame(width: 52, height: 52)
                    .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text(drive.title)
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(TD.text)
                            .lineLimit(1)
                        if drive.chatId == activeDrive?.chatId {
                            TDPill(text: "当前")
                        }
                    }
                    Text("\(Int(drive.documentCount)) 个文件")
                        .font(.system(size: 13))
                        .foregroundStyle(TD.muted)
                }
                Spacer(minLength: 6)
                Image(systemName: "chevron.right")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(TD.muted.opacity(0.55))
            }
            .padding(12)
            .background(TD.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .shadow(color: TD.cardShadow, radius: 10, x: 0, y: 4)
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button {
                renameTarget = drive
                renameText = drive.title
            } label: {
                Label("重命名", systemImage: "pencil")
            }
            Button(role: .destructive) {
                renameTarget = nil
                pendingDelete = drive
            } label: {
                Label("删除驱动器", systemImage: "trash")
            }
        }
    }

    private var newDriveCard: some View {
        Button {
            name = ""
            creating = true
        } label: {
            HStack(spacing: 12) {
                TDIconBadge(systemName: "plus", tint: TD.primary, size: 52)
                VStack(alignment: .leading, spacing: 3) {
                    Text("连接新的驱动器")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(TD.text)
                    Text("在 Telegram 里新建频道，或接入已有的驱动器")
                        .font(.system(size: 12))
                        .foregroundStyle(TD.muted)
                        .lineLimit(1)
                        .minimumScaleFactor(0.85)
                }
                Spacer(minLength: 4)
            }
            .padding(12)
            .background(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .fill(TD.surface.opacity(0.55))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .strokeBorder(TD.primary.opacity(0.30), style: StrokeStyle(lineWidth: 1, dash: [5, 4]))
            )
        }
        .buttonStyle(.plain)
    }

    private var quickSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "本机", actionTitle: "图库", action: onOpenGallery)
            HStack(spacing: 10) {
                quickTile(icon: "arrow.up.circle.fill", title: "上传任务", detail: "\(model.uploads.count) 条记录") {
                    showingUploads = true
                }
                quickTile(icon: "arrow.down.circle.fill", title: "已下载", detail: "\(model.savedFiles.count) 个文件") {
                    showingSaved = true
                }
            }
        }
    }

    /// Newest pictures and videos across every drive, the row the mock calls 「最近」.
    private var recentEntries: [RecentEntry] {
        var rows: [RecentEntry] = []
        for drive in model.drives {
            for file in model.files(for: drive.chatId)
            where file.trashedAt == nil && file.wantsThumbnail {
                rows.append(RecentEntry(drive: drive, file: file))
            }
        }
        rows.sort { $0.file.dateSeconds > $1.file.dateSeconds }
        return Array(rows.prefix(12))
    }

    private var recentSection: some View {
        let entries = recentEntries
        return VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "最近", actionTitle: "图库", action: onOpenGallery)
            if entries.isEmpty {
                Text("上传的图片和视频会按时间出现在这里。")
                    .font(.system(size: 13))
                    .foregroundStyle(TD.muted)
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(alignment: .top, spacing: 10) {
                        ForEach(entries) { entry in
                            NavigationLink {
                                FilesView(drive: entry.drive)
                            } label: {
                                RecentTile(file: entry.file)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.vertical, 2)
                }
            }
        }
    }

    private func quickTile(icon: String, title: String, detail: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 12) {
                Image(systemName: icon)
                    .font(.system(size: 21))
                    .foregroundStyle(TD.primary)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(TD.text)
                    Text(detail)
                        .font(.system(size: 12))
                        .foregroundStyle(TD.muted)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(14)
            .background(TD.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .shadow(color: TD.cardShadow, radius: 10, x: 0, y: 4)
        }
        .buttonStyle(.plain)
    }
}

/// One entry of the home screen's recent strip: a file plus the drive it came from.
private struct RecentEntry: Identifiable {
    let drive: DriveSnapshot
    let file: FileSnapshot

    /// Message ids are unique inside a channel; pairing with the chat keeps the key stable.
    var id: String { "\(drive.chatId)-\(file.messageId)" }
}

/// A square recent thumbnail with the file name underneath.
private struct RecentTile: View {
    let file: FileSnapshot

    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            ZStack {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(Color.secondary.opacity(0.12))
                if let thumbnail {
                    Image(uiImage: thumbnail)
                        .resizable()
                        .scaledToFill()
                } else {
                    Image(systemName: file.mimeType.lowercased().hasPrefix("video/")
                          ? "play.rectangle"
                          : "photo")
                        .font(.system(size: 18))
                        .foregroundStyle(TD.muted)
                }
            }
            .frame(width: 88, height: 88)
            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(alignment: .topTrailing) {
                if file.locked {
                    Image(systemName: "lock.fill")
                        .font(.system(size: 9, weight: .bold))
                        .foregroundStyle(.white)
                        .padding(4)
                        .background(Color.orange.opacity(0.9), in: RoundedRectangle(cornerRadius: 5))
                        .padding(5)
                }
            }
            Text(file.fileName)
                .font(.system(size: 11))
                .foregroundStyle(TD.muted)
                .lineLimit(1)
                .frame(width: 88, alignment: .leading)
        }
        .task(id: "\(file.messageId)|\(model.previewRevision)") {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            model.thumbnail(for: file) { data in
                guard let data, let image = UIImage(data: data) else { return }
                thumbnail = image
            }
        }
    }
}

/// The square thumbnail of a drive: the channel photo when there is one, otherwise the first
/// letter on the cobalt gradient.
private struct DriveCover: View {
    let photoPath: String
    let title: String

    var body: some View {
        ZStack {
            if !photoPath.isEmpty, let image = UIImage(contentsOfFile: photoPath) {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
            } else {
                LinearGradient(
                    colors: [Color(hex: 0x2A63E8), Color(hex: 0x16389E)],
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                )
                Text(String(title.prefix(1)))
                    .font(.system(size: 22, weight: .bold))
                    .foregroundStyle(.white)
            }
        }
    }
}

/// One row in the group list.
///
/// Written as its own type rather than inlined so the selected/unselected styling and the indent
/// are described once: three call sites draw this row and they must look identical.
private struct GroupRow: View {
    let name: String
    let path: String?
    let count: Int
    var depth: Int = 0
    let selected: Bool
    /// Whether this group has subfolders, and so whether a fold control is drawn at all.
    var collapsible: Bool = false
    var collapsed: Bool = false
    /// Nil for the "all files" row, which has nothing to fold.
    var toggleFold: (() -> Void)? = nil
    let action: () -> Void

    var body: some View {
        HStack(spacing: 8) {
            // Chevron and folder icon are separate so the tap targets do not overlap: the chevron
            // folds, the rest of the row selects. Putting both on one button would make folding the
            // only thing a tap could ever do.
            if let toggleFold, collapsible {
                Button(action: toggleFold) {
                    Image(systemName: collapsed ? "chevron.right" : "chevron.down")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: 20, alignment: .center)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            } else if collapsible {
                // Space reserved so names line up whether or not a row has subfolders.
                Color.clear.frame(width: 20, height: 1)
            }
            Button(action: action) {
                HStack(spacing: 8) {
                    // Indented by depth so a nested path reads as nested. The padding is capped at
                    // three levels: beyond that the name would be pushed off a phone's width.
                    Image(systemName: path == nil ? "tray.full" : "folder")
                        .foregroundStyle(selected ? Color.accentColor : Color.secondary)
                        .padding(.leading, CGFloat(min(depth, 3)) * 12)
                    Text(name)
                        .foregroundStyle(.primary)
                    Spacer()
                    Text("\(count)")
                        .foregroundStyle(.secondary)
                        .font(.footnote)
                    if selected {
                        Image(systemName: "checkmark")
                            .foregroundStyle(Color.accentColor)
                            .font(.footnote.weight(.semibold))
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
    }
}

/// How the file list is ordered.
///
/// Its own type so the menu, the label and the comparison stay in one place: a sort applied in two
/// branches (the tree and the flat list) has to be the same sort in both.
enum FileSort: String, CaseIterable, Identifiable {
    case dateNewest
    case dateOldest
    case nameAscending
    case nameDescending
    case sizeLargest

    var id: String { rawValue }

    var label: String {
        switch self {
        case .dateNewest: return "最新优先"
        case .dateOldest: return "最早优先"
        case .nameAscending: return "名称 A→Z"
        case .nameDescending: return "名称 Z→A"
        case .sizeLargest: return "体积从大到小"
        }
    }

    var symbol: String {
        switch self {
        case .dateNewest, .dateOldest: return "calendar"
        case .nameAscending, .nameDescending: return "textformat"
        case .sizeLargest: return "arrow.up.arrow.down.square"
        }
    }
}

struct FilesView: View {
    let drive: DriveSnapshot
    @EnvironmentObject private var model: AppModel

    @State private var nextFrom: Int64 = 0
    @State private var loading = false
    @State private var showingImporter = false
    /// The album picker, and the item it handed back.
    ///
    /// Separate from `showingImporter` on purpose: the Files browser returns a URL that can be
    /// uploaded as-is, while a photo library item has to be copied out first, so the two entry
    /// points cannot share one flag without one of them losing its result.
    @State private var pickingPhoto = false
    @State private var pickedItem: PhotosPickerItem?
    @State private var confirmDelete: [FileSnapshot] = []
    @State private var showingConfirmDelete = false
    /// A folder waiting for confirmation before it, and its files, go to the trash.
    @State private var confirmFolderTrash: FolderSnapshot?
    /// Nil means "every file in the drive", which is how the first screen opens. A selected group
    /// filters the list instead of navigating, so the drive's other files stay one tap away.
    @State private var selectedGroup: String?
    @State private var showingNewGroup = false
    @State private var newGroupName = ""
    /// The folder being renamed, by path. A path rather than a snapshot: the row it came from is
    /// rebuilt on every files-changed push, and holding the old one would rename a folder that is no
    /// longer on screen.
    @State private var renameFolderPath: String?
    @State private var renameText = ""
    /// The file whose name is being edited, and the text in the field.
    @State private var renameFileTarget: FileSnapshot?
    @State private var renameFileText = ""
    /// What is being moved - one files, several files, or a folder as a whole.
    @State private var moveTargets: [FileSnapshot] = []
    @State private var moveFolderPath: String?
    /// The destination chosen in the picker; empty means the drive root.
    @State private var moveDestination = ""
    @State private var showingMovePicker = false
    /// Where the user chose to move to, held until they confirm it.
    @State private var pendingMoveDestination: String?
    @State private var showingMoveConfirm = false

    /// Search text. Non-empty switches the list to a flat result list, because a hit buried under a
    /// collapsed branch is not an answer to what the user typed.
    @State private var searchText = ""
    @State private var sortOrder: FileSort = .dateNewest
    /// Large-thumbnail grid instead of the row list. Kept as a view switch rather than a separate
    /// screen: the same rows, filtered the same way, only drawn bigger.
    @State private var gridMode = false
    /// Show only files this device has downloaded.
    @State private var savedOnly = false
    /// The file opened from the list, handed to Quick Look.
    @State private var previewPath: String?
    /// Files whose viewer was requested before the bytes arrived, keyed by remote id.
    ///
    /// A tap that needs a download used to end with a file in the folder and no viewer: the user had
    /// to find the row again and tap it a second time. Remembering the intent lets the viewer open
    /// itself the moment the download finishes.
    @State private var pendingOpen: Set<String> = []
    @State private var showingClearCache = false
    @State private var showingTrash = false
    @State private var showingGallery = false

    /// The folder the list is showing; empty is the drive root.
    ///
    /// The desktop build browses one folder at a time rather than expanding a tree, and this is the
    /// whole of that state: the breadcrumb, the subfolder rows and the file rows are all derived
    /// from this path, so there is nothing else that can disagree with it.
    @State private var folderPath = ""

    /// Paths whose subfolders are hidden.
    ///
    /// Kept here rather than in the model because it is pure presentation: nothing outside this
    /// screen reads it, it never has to survive the view being rebuilt by an upload, and writing it
    /// to the settings file would make a preference out of what is really just "I scrolled past this
    /// once". Collapsed rather than expanded, because a deep tree arrives mostly open and the state
    /// that needs remembering is the branch the user closed.
    @State private var collapsedGroups: Set<String> = []

    /// Groups for this drive, rebuilt by the model whenever its files change.
    private var groups: [GroupSnapshot] { model.groups(for: drive.chatId) }

    /// One drawable row: a folder, or a file, in the order the tree reads.
    enum TreeRow: Identifiable {
        case folder(GroupSnapshot)
        case file(FileSnapshot)

        var id: String {
            switch self {
            case .folder(let group): return "f:\(group.path)"
            case .file(let file): return "m:\(file.messageId)"
            }
        }
    }

    /// Whether the list is drawn as a tree (folders with their content beneath) or as a flat grid.
    ///
    /// Searching always goes flat: a hit three levels down is what the user asked for, and burying
    /// it under two collapsed folders would hide the answer they typed for.
    private var showingTree: Bool {
        searchText.isEmpty && !gridMode
    }

    /// Every file, filtered by the search field and the "saved only" switch, in the chosen order.
    private var flatFiles: [FileSnapshot] {
        var rows = files
        if savedOnly { rows = rows.filter { $0.localPath != nil } }
        let needle = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if !needle.isEmpty {
            rows = rows.filter {
                $0.fileName.lowercased().contains(needle) ||
                $0.folderPath.lowercased().contains(needle)
            }
        }
        return sorted(rows)
    }

    /// Applies the chosen order, once, so the tree and the flat list cannot disagree.
    private func sorted(_ rows: [FileSnapshot]) -> [FileSnapshot] {
        switch sortOrder {
        case .dateNewest:
            return rows.sorted { $0.messageId > $1.messageId }
        case .dateOldest:
            return rows.sorted { $0.messageId < $1.messageId }
        case .nameAscending:
            return rows.sorted {
                $0.fileName.localizedStandardCompare($1.fileName) == .orderedAscending
            }
        case .nameDescending:
            return rows.sorted {
                $0.fileName.localizedStandardCompare($1.fileName) == .orderedDescending
            }
        case .sizeLargest:
            return rows.sorted { $0.sizeBytes > $1.sizeBytes }
        }
    }

    /// The files whose manifest names exactly [path]. Nil is the drive root.
    private func directFiles(in path: String?) -> [FileSnapshot] {
        let wanted = path ?? ""
        let here = files.filter { $0.folderPath == wanted }
        return sorted(savedOnly ? here.filter { $0.localPath != nil } : here)
    }

    /// The parent of a group path, or nil at the top level.
    private func parentOf(_ path: String) -> String? {
        guard let slash = path.lastIndex(of: "/") else { return nil }
        let parent = String(path[path.startIndex..<slash])
        return parent.isEmpty ? nil : parent
    }

    /// The tree, flattened depth-first, with each folder followed immediately by its own content.
    ///
    /// This is the fix for "the subfolders do not sit under their parent": the rows used to be two
    /// separate flat lists - every folder, then every file - so expanding a folder pushed its
    /// children away from the files they belong to. Here a folder, its subfolders and its own files
    /// are adjacent by construction, and a collapsed branch simply stops the walk.
    private var treeRows: [TreeRow] {
        level(parent: nil)
    }

    private func level(parent: String?) -> [TreeRow] {
        let folders = groups
            .filter { parentOf($0.path) == parent }
            .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
        var rows: [TreeRow] = []
        for folder in folders {
            rows.append(.folder(folder))
            if collapsedGroups.contains(folder.path) { continue }
            rows.append(contentsOf: level(parent: folder.path))
        }
        rows.append(contentsOf: directFiles(in: parent).map { TreeRow.file($0) })
        return rows
    }

    /// Flips one branch without touching the others.
    private func toggleFold(_ path: String) {
        if collapsedGroups.contains(path) {
            collapsedGroups.remove(path)
        } else {
            collapsedGroups.insert(path)
        }
    }

    /// One file row with its long-press menu, wherever the list draws it.
    ///
    /// Written once because three call sites draw the same row - the tree, the flat search result
    /// and the "saved only" list - and a menu that only some of them had was the same file behaving
    /// differently depending on how you reached it.
    @ViewBuilder
    private func fileRow(_ file: FileSnapshot) -> some View {
        FileRow(file: file, siblings: visibleFiles)
            .id(file.messageId)
            .contextMenu {
                Button { openFile(file) } label: {
                    Label(isSaved(file) ? "打开" : "下载并打开",
                          systemImage: isSaved(file) ? "eye" : "arrow.down.circle")
                }
                Button {
                    renameFileText = file.fileName
                    renameFileTarget = file
                } label: {
                    Label("重命名", systemImage: "pencil")
                }
                Button {
                    moveTargets = [file]
                    moveFolderPath = nil
                    moveDestination = file.folderPath
                    showingMovePicker = true
                } label: {
                    Label("移动到…", systemImage: "folder")
                }
                Button(role: .destructive) {
                    confirmDelete = [file]
                    showingConfirmDelete = true
                } label: {
                    Label("删除", systemImage: "trash")
                }
            }
    }

    private func isSaved(_ file: FileSnapshot) -> Bool {
        if let path = file.localPath, !path.isEmpty { return true }
        return false
    }

    /// Opens a file this device already holds, or starts the download that will let it.
    ///
    /// The path comes from the model rather than from the row, because the row carries the path that
    /// was true when the list was published: an encrypted file saved by an older build still names
    /// its `.tde` container, and asking the model gives it the chance to decrypt into a readable copy
    /// first. Three outcomes - open now, download and open, or a reason it cannot be opened.
    private func openFile(_ file: FileSnapshot) {
        model.prepareView(file) { path, message in
            if let path {
                previewPath = path
            } else if let message {
                model.report(message)
            } else {
                pendingOpen.insert(file.remoteFileId)
                model.download(file)
            }
        }
    }

    /// Opens whichever pending file has finished downloading.
    ///
    /// Called on every downloads change; a completed row is the only signal that the bytes a pending
    /// tap was waiting for are finally readable.
    private func drainPendingOpen() {
        guard !pendingOpen.isEmpty else { return }
        for download in model.downloads where pendingOpen.contains(download.remoteFileId) {
            guard download.isCompleted, !download.localPath.isEmpty else { continue }
            pendingOpen.remove(download.remoteFileId)
            previewPath = download.localPath
        }
    }

    /// True when some group sits beneath [path].
    ///
    /// Drives the chevron: showing one on a leaf would promise a fold that does nothing.
    private func hasChildren(_ path: String) -> Bool {
        groups.contains { $0.path.hasPrefix(path + "/") }
    }

    /// The name of the folder being shown, for the header and the empty state.
    private var folderTitle: String {
        listing.crumbs.last?.name.isEmpty == false
            ? (listing.crumbs.last?.name ?? "")
            : "全部文件"
    }

    /// The header count. Pulled out of the view body because a ternary between an Int32 cast and an
    /// array count inside a Text interpolation is the kind of expression the type-checker gives up on.
    private var countLabel: String {
        if searchText.isEmpty {
            return "\(Int(listing.totalFileCount))"
        }
        return "\(visibleFiles.count)"
    }

    /// The breadcrumb, drawn as one row inside the list so it scrolls with the content and cannot be
    /// pushed off screen by the search bar.
    private var breadcrumbRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 4) {
                ForEach(Array(listing.crumbs.enumerated()), id: \.offset) { pair in
                    let crumb = pair.element
                    if pair.offset > 0 {
                        Image(systemName: "chevron.right")
                            .font(.caption2)
                            .foregroundStyle(Color.secondary)
                    }
                    Button {
                        folderPath = crumb.path
                    } label: {
                        Text(crumb.name.isEmpty ? "全部文件" : crumb.name)
                            .font(.subheadline.weight(crumb.path == folderPath ? .semibold : .regular))
                            .foregroundStyle(crumb.path == folderPath ? Color.accentColor : Color.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.vertical, 2)
        }
        .listRowInsets(EdgeInsets(top: 2, leading: 16, bottom: 2, trailing: 16))
    }

    /// The open folder's contents, straight from the facade.
    ///
    /// Recomputed on each pass instead of cached: it costs one walk of the files already in memory,
    /// and a cached copy would have to be invalidated on every files-changed push - the exact class
    /// of bug that made the old tree show a folder's files in the wrong place.
    private var listing: FolderListingSnapshot {
        model.folderListing(
            chatId: drive.chatId,
            path: folderPath,
            sort: sortKey,
            ascending: sortAscending
        )
    }

    /// The chosen order in the facade's terms, so the folder rows and the file rows share one order
    /// instead of the shell re-sorting a list Kotlin already sorted.
    private var sortKey: String {
        switch sortOrder {
        case .dateNewest, .dateOldest: return "date"
        case .nameAscending, .nameDescending: return "name"
        case .sizeLargest: return "size"
        }
    }

    private var sortAscending: Bool {
        switch sortOrder {
        case .dateNewest, .nameDescending, .sizeLargest: return false
        default: return true
        }
    }

    /// The files the list is actually drawing, for the empty state and the header count.
    ///
    /// A search switches to the flat result list: a hit three folders down is the answer the user
    /// typed for, and hiding it inside the folder they happen to be standing in would not be.
    private var visibleFiles: [FileSnapshot] {
        if !searchText.isEmpty { return flatFiles }
        let here = listing.files
        return savedOnly ? here.filter { $0.localPath != nil } : here
    }

    /// The list lives in the model, not here. An upload inserts its own row into
    /// `model.filesByChat`, and a view-owned array would never hear about it.
    private var files: [FileSnapshot] { model.files(for: drive.chatId) }

    /// Rows still in flight for this drive, newest first.
    private var uploads: [UploadSnapshot] {
        model.uploads.filter { $0.chatId == drive.chatId && !$0.isCompleted }
    }

    /// Downloads worth a row: running now, or stopped with a reason.
    ///
    /// Not filtered by drive. A download carries only a remote id, and hiding a running transfer
    /// because the user walked into another folder would leave it with no visible way to cancel it.
    private var activeDownloads: [DownloadSnapshot] {
        // Paused transfers belong here too: a row that vanished when the user paused it would leave
        // no visible way to start it again.
        model.downloads.filter { $0.isLive }
    }

    /// A cheap value that changes exactly when a download moves or finishes.
    ///
    /// Used as the trigger for opening a pending file, because the array itself is bridged from
    /// Kotlin and comparing it is neither obvious nor free.
    private var downloadsSignature: String {
        model.downloads
            .map { "\($0.remoteFileId)/\($0.transferredBytes)/\($0.localPath)/\($0.isCompleted)" }
            .joined(separator: "|")
    }

    var body: some View {
        ScrollViewReader { proxy in
            List {
                if !uploads.isEmpty {
                    Section("正在上传") {
                        ForEach(uploads, id: \.localId) { upload in
                            UploadRow(upload: upload)
                        }
                    }
                }
                if !activeDownloads.isEmpty {
                    Section {
                        ForEach(activeDownloads, id: \.remoteFileId) { download in
                            DownloadRow(
                                download: download,
                                name: model.fileName(forRemoteId: download.remoteFileId),
                                file: model.file(forRemoteId: download.remoteFileId),
                                cancel: { model.cancelDownload(remoteId: download.remoteFileId) },
                                pause: { model.pauseDownload(remoteId: download.remoteFileId) },
                                resume: { model.resumeDownload(download) }
                            )
                        }
                    } header: {
                        Text("正在下载")
                    } footer: {
                        Text("下载完成后会自动打开；加密文件会先解密再交给播放器。")
                            .font(.caption2)
                    }
                }
                if model.isIndexing(drive.chatId) {
                    Section {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("正在读取频道，已找到 \(model.indexProgress(drive.chatId) ?? 0) 个文件…")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } footer: {
                        Text("读完后会写入本地缓存，下次打开直接显示，不再重新扫描。")
                            .font(.caption2)
                    }
                }
                Section {
                    if searchText.isEmpty {
                        // Breadcrumb, then this folder's subfolders, then its files. One level at a
                        // time is the desktop build's model and it is what makes the parent of a row
                        // unambiguous: there is only one list, so nothing can be drawn under the
                        // wrong folder.
                        if listing.crumbs.count > 1 {
                            breadcrumbRow
                        }
                        ForEach(listing.folders, id: \.path) { folder in
                            GroupRow(
                                name: folder.name,
                                path: folder.path,
                                // What a collapsed row shows there: everything beneath it, not just
                                // the files sitting directly in it.
                                count: Int(folder.totalFileCount),
                                depth: 0,
                                selected: false
                            ) {
                                folderPath = folder.path
                            }
                            .contextMenu {
                                Button {
                                    renameFolderPath = folder.path
                                    renameText = folder.name
                                } label: {
                                    Label("重命名", systemImage: "pencil")
                                }
                                Button {
                                    moveTargets = []
                                    moveFolderPath = folder.path
                                    moveDestination = parentPath(of: folder.path)
                                    showingMovePicker = true
                                } label: {
                                    Label("移动到…", systemImage: "folder")
                                }
                                Button(role: .destructive) {
                                    // A folder that holds files takes them with it, so this asks
                                    // first even though the trash makes it recoverable: a list that
                                    // vanishes on one tap reads as data loss until you find it again.
                                    if folder.totalFileCount > 0 {
                                        confirmFolderTrash = folder
                                    } else {
                                        trashFolder(folder.path)
                                    }
                                } label: {
                                    Label("移到回收站", systemImage: "trash")
                                }
                            }
                        }
                    }
                    if gridMode {
                        LazyVGrid(
                            columns: [GridItem(.adaptive(minimum: 96), spacing: 10)],
                            spacing: 10
                        ) {
                            ForEach(visibleFiles, id: \.messageId) { file in
                                FileTile(
                                    file: file,
                                    siblings: visibleFiles,
                                    open: { openFile(file) },
                                    download: { model.download(file) }
                                )
                            }
                        }
                        .padding(.vertical, 4)
                    } else {
                        ForEach(visibleFiles, id: \.messageId) { file in
                            fileRow(file)
                        }
                    }
                    if nextFrom != 0 && !gridMode {
                        ProgressView()
                            .frame(maxWidth: .infinity)
                            .task { loadMore() }
                    }
                } header: {
                    HStack {
                        Text(folderTitle)
                        Spacer()
                        if savedOnly {
                            Image(systemName: "arrow.down.circle.fill")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Text(countLabel)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .onChange(of: files.first?.messageId) { newest in
                // Only scroll when the new head is the file this device just uploaded. A plain
                // refresh also moves the head (another device added something), and jumping the
                // list under the user's finger in that case reads as a bug.
                //
                // Matched by name, not by the completed-upload record: the facade retires that
                // record the moment it inserts the row, so it is already gone by the time this
                // runs. The marker is consumed here, which is what keeps one upload to one scroll.
                guard let newest, let head = files.first else { return }
                guard model.consumeUploadMarker(chatId: drive.chatId, fileName: head.fileName) else {
                    return
                }
                withAnimation { proxy.scrollTo(newest, anchor: .top) }
            }
            // Opening a file that had to download first: the row turning COMPLETED is the signal, and
            // the pending id is what decides which viewer opens.
            .onChange(of: downloadsSignature) { _ in
                drainPendingOpen()
            }
        }
        .navigationTitle(drive.title)
        // Always visible, not scrolled away with the list: filtering a drive of several thousand
        // files is the main reason to reach for it, and that is exactly when the top of the list is
        // far off screen.
        .searchable(
            text: $searchText,
            placement: .navigationBarDrawer(displayMode: .always),
            prompt: "搜索文件名或分组"
        )
        .sheet(isPresented: Binding(
            get: { previewPath != nil },
            set: { if !$0 { previewPath = nil } }
        )) {
            if let previewPath {
                QuickLookPreview(url: URL(fileURLWithPath: previewPath))
                    .ignoresSafeArea()
            }
        }
        .sheet(isPresented: $showingTrash) {
            NavigationStack {
                TrashView(drive: drive)
            }
        }
        .sheet(isPresented: $showingGallery) {
            NavigationStack {
                GalleryView(drive: drive)
            }
        }
        .confirmationDialog(
            "清除本地缓存？",
            isPresented: $showingClearCache,
            titleVisibility: .visible
        ) {
            Button("清除", role: .destructive) {
                model.clearCachedListings {}
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("只清掉本地保存的列表和分组结构，不会删除已经下载到这台设备的文件。下次打开频道会重新扫描一次。")
        }
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                // Everything that changes how the same rows are shown, plus the two explicit
                // refresh paths: "刷新最新" is one search of the newest page, "重新扫描频道" is the
                // only action that walks the whole channel again.
                Menu {
                    Picker("排序", selection: $sortOrder) {
                        ForEach(FileSort.allCases) { order in
                            Label(order.label, systemImage: order.symbol).tag(order)
                        }
                    }
                    Toggle(isOn: $gridMode) {
                        Label("大缩略图", systemImage: "square.grid.2x2")
                    }
                    Toggle(isOn: $savedOnly) {
                        Label("只看已下载", systemImage: "arrow.down.circle")
                    }
                    Divider()
                    Button {
                        model.refreshHead(drive.chatId)
                    } label: {
                        Label("刷新最新", systemImage: "arrow.clockwise")
                    }
                    Button {
                        model.rescanIndex(drive.chatId)
                    } label: {
                        Label("重新扫描频道", systemImage: "arrow.triangle.2.circlepath")
                    }
                    .disabled(model.isIndexing(drive.chatId))
                    Divider()
                    Button(role: .destructive) {
                        showingClearCache = true
                    } label: {
                        Label("清除本地缓存", systemImage: "trash.slash")
                    }
                } label: {
                    Image(systemName: "line.3.horizontal.decrease.circle")
                }
            }
            ToolbarItem(placement: .primaryAction) {
                // Two importers, because they answer different questions: "send the video I just
                // shot" starts in the album, "send this PDF I was given" starts in Files. Offering
                // only one of them makes the other impossible.
                //
                // The menu itself stays enabled while an upload runs: creating a group uploads
                // nothing, and the group list's own button lives in a header that is hidden until
                // the first group exists - so disabling the whole menu would leave a fresh drive
                // with no way to create one.
                Menu {
                    Button {
                        pickingPhoto = true
                    } label: {
                        Label("照片或视频", systemImage: "photo.on.rectangle")
                    }
                    .disabled(model.uploadInProgress)
                    Button {
                        showingImporter = true
                    } label: {
                        Label("从“文件”中选择", systemImage: "folder")
                    }
                    .disabled(model.uploadInProgress)
                    Divider()
                    Button {
                        newGroupName = ""
                        showingNewGroup = true
                    } label: {
                        Label("新建分组", systemImage: "folder.badge.plus")
                    }
                } label: {
                    Image(systemName: "plus")
                }
            }
            // Gallery and trash are their own buttons rather than entries in a menu: both are
            // places you go to look at things, and one tap is the difference between a place and a
            // hidden command.
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    showingGallery = true
                } label: {
                    Image(systemName: "photo.stack")
                }
                .accessibilityLabel("图库")
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    showingTrash = true
                } label: {
                    Image(systemName: "trash")
                }
                .accessibilityLabel("回收站")
            }
        }
        .fileImporter(
            isPresented: $showingImporter,
            // `.data` alone rejects most of what a phone actually holds. `.item` keeps documents,
            // archives and anything else the Files app can hand over.
            allowedContentTypes: [.item],
            allowsMultipleSelection: false
        ) { result in
            guard case .success(let urls) = result, let url = urls.first else { return }
            let gotAccess = url.startAccessingSecurityScopedResource()
            defer { if gotAccess { url.stopAccessingSecurityScopedResource() } }
            model.upload(url, to: drive, folderPath: folderPath) { _ in }
        }
        .albumPicker(isPresented: $pickingPhoto, item: $pickedItem)
        .onChange(of: pickedItem) { item in
            guard let item else { return }
            pickedItem = nil
            model.upload(picked: item, to: drive, folderPath: folderPath) { _ in }
        }
        .refreshable { reload() }
        .task {
            // Always asks, even when this drive's rows are already in memory. The cached page is
            // published first, so nothing flickers; the request then only confirms the head and
            // brings in anything another device added since. Skipping the call when `files` was
            // non-empty (the earlier behaviour) meant a drive reopened from the list never saw new
            // files until the next cold start.
            reload()
            // Then read the rest of the channel in the background. The first page is one search and
            // is what the screen shows; the walk that follows is what makes the counts and the group
            // tree describe the whole drive instead of that one page. The facade skips it when a
            // walk is already running, so appearing here twice in a row costs nothing.
            model.startIndex(drive.chatId)
        }
        .overlay {
            if visibleFiles.isEmpty && uploads.isEmpty && !loading {
                ContentUnavailableViewCompat(
                    title: searchText.isEmpty && folderPath.isEmpty ? "驱动器是空的" : "这里还没有文件",
                    message: searchText.isEmpty && folderPath.isEmpty
                        ? "在 Telegram 里往这个频道发送的文件也会显示在这里。"
                        : "上传文件到“\(folderTitle)”，或点上面的面包屑回到上一层。"
                )
            }
        }
        .alert("新建分组", isPresented: $showingNewGroup) {
            TextField("分组名称", text: $newGroupName)
            Button("创建") {
                let wanted = newGroupName.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !wanted.isEmpty else { return }
                // The folder belongs where the user is standing. Passing the typed name alone was
                // the bug that put a folder made inside "照片/2024" at the drive root: `createGroup`
                // takes a full path, and the name is only the last segment of it.
                let combined = folderPath.isEmpty ? wanted : folderPath + "/" + wanted
                model.createGroup(chatId: drive.chatId, path: combined) { message in
                    if let message {
                        model.lastError = message
                        return
                    }
                    // Follow the path the facade actually stored, which is the normalised one:
                    // Kotlin collapses doubled and trailing separators, so selecting the raw text
                    // would filter the list to nothing and look like the files had vanished.
                    if let stored = Self.normaliseGroupPath(combined) { folderPath = stored }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("分组会建在当前目录 \(folderTitle) 下；用 / 分隔可以继续建子分组，例如“2024/夏天”。分组保存在文件的描述里，其他端也能看到。")
        }
        .alert("重命名分组", isPresented: Binding(
            get: { renameFolderPath != nil },
            set: { if !$0 { renameFolderPath = nil } }
        )) {
            TextField("分组名称", text: $renameText)
            Button("保存") {
                guard let target = renameFolderPath else { return }
                let wanted = renameText.trimmingCharacters(in: .whitespacesAndNewlines)
                renameFolderPath = nil
                guard !wanted.isEmpty else { return }
                let parent = parentPath(of: target)
                let renamed = parent.isEmpty ? wanted : parent + "/" + wanted
                model.renameFolder(chatId: drive.chatId, path: target, name: wanted) { message in
                    if let message {
                        model.lastError = message
                        return
                    }
                    // The folder's path changed, so a view standing inside it must follow or it
                    // would be listing a folder that no longer exists.
                    if folderPath == target || folderPath.hasPrefix(target + "/") {
                        folderPath = renamed + String(folderPath.dropFirst(target.count))
                    }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("会改写这个分组下每个文件的描述，所以其他设备也会看到新名称。文件较多时需要一会儿。")
        }
        .confirmationDialog(
            deleteTitle,
            isPresented: $showingConfirmDelete,
            titleVisibility: .visible
        ) {
            Button("移到回收站", role: .destructive) {
                model.moveToTrash(
                    chatId: drive.chatId,
                    messageIds: confirmDelete.map { $0.messageId }
                ) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("文件会进入回收站，可以随时恢复；在回收站里再删除才会真正从频道里消失。")
        }
        .confirmationDialog(
            folderTrashTitle,
            isPresented: Binding(
                get: { confirmFolderTrash != nil },
                set: { if !$0 { confirmFolderTrash = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("移到回收站", role: .destructive) {
                if let folder = confirmFolderTrash {
                    trashFolder(folder.path)
                }
                confirmFolderTrash = nil
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("文件夹和里面的文件会一起进回收站，恢复时也一起回来。")
        }
        .alert("重命名文件", isPresented: Binding(
            get: { renameFileTarget != nil },
            set: { if !$0 { renameFileTarget = nil } }
        )) {
            TextField("文件名称", text: $renameFileText)
            Button("保存") {
                guard let target = renameFileTarget else { return }
                let wanted = renameFileText.trimmingCharacters(in: .whitespacesAndNewlines)
                renameFileTarget = nil
                guard !wanted.isEmpty else { return }
                model.renameFile(
                    chatId: drive.chatId,
                    messageId: target.messageId,
                    name: wanted
                ) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("名称写在文件的消息描述里，其他设备也会看到。没填扩展名时会保留原来的。")
        }
        .sheet(isPresented: $showingMovePicker) {
            MoveDestinationPicker(
                folders: movableFolders,
                selection: moveDestination
            ) { chosen in
                showingMovePicker = false
                // Picking a place is not the same as agreeing to go there: a move rewrites the
                // caption on the channel, so every other device sees it and the old placement is
                // gone. The destination is held here until the user confirms it.
                pendingMoveDestination = chosen
                showingMoveConfirm = true
            }
        }
        .confirmationDialog(moveConfirmTitle, isPresented: $showingMoveConfirm, titleVisibility: .visible) {
            Button("移动") {
                if let destination = pendingMoveDestination {
                    commitMove(to: destination)
                }
                pendingMoveDestination = nil
            }
            Button("取消", role: .cancel) {
                pendingMoveDestination = nil
                moveFolderPath = nil
                moveTargets = []
            }
        } message: {
            Text("移动会改写文件的消息描述，其他设备也会看到。")
        }
    }

    /// Names the thing being moved and where it is going, because "移动？" alone leaves the user
    /// re-reading the picker they just dismissed.
    private var moveConfirmTitle: String {
        let chosen = pendingMoveDestination ?? ""
        let place = chosen.isEmpty ? "驱动器根目录" : "“\(nameOf(path: chosen))”"
        if let folder = moveFolderPath {
            return "把文件夹“\(nameOf(path: folder))”移动到\(place)？"
        }
        if moveTargets.count == 1, let only = moveTargets.first {
            return "把“\(only.fileName)”移动到\(place)？"
        }
        return "把 \(moveTargets.count) 个文件移动到\(place)？"
    }

    private var folderTrashTitle: String {
        guard let folder = confirmFolderTrash else { return "移到回收站？" }
        return "把“\(folder.name)”和其中 \(folder.totalFileCount) 个文件移到回收站？"
    }

    /// Moves a folder, and everything under it, to the trash.
    private func trashFolder(_ path: String) {
        model.trashFolder(chatId: drive.chatId, path: path) { message in
            if let message { model.lastError = message }
            // Standing inside the folder that just left the listing would show an empty screen
            // with no way back, so the view steps up to its parent.
            if folderPath == path || folderPath.hasPrefix(path + "/") {
                folderPath = parentPath(of: path)
            }
        }
    }

    private func parentPath(of path: String) -> String {
        guard let cut = path.lastIndex(of: "/") else { return "" }
        return String(path[path.startIndex..<cut])
    }

    private func nameOf(path: String) -> String {
        guard let cut = path.lastIndex(of: "/") else { return path }
        return String(path[path.index(after: cut)...])
    }

    /// The folders a move may target: everything except the folder being moved and its subtree,
    /// which [IosAppFacade.moveFolder] would refuse anyway - offering it would be offering a failure.
    private var movableFolders: [String] {
        let blocked = moveFolderPath?.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        return model.folderPaths(chatId: drive.chatId).filter { path in
            guard let blocked, !blocked.isEmpty else { return true }
            return path != blocked && !path.hasPrefix(blocked + "/")
        }
    }

    private func commitMove(to destination: String) {
        if let path = moveFolderPath {
            let leaf = nameOf(path: path)
            model.moveFolder(chatId: drive.chatId, path: path, to: destination) { message in
                if let message {
                    model.lastError = message
                    return
                }
                // Following the folder that moved keeps the user where they were standing.
                if folderPath == path || folderPath.hasPrefix(path + "/") {
                    let moved = destination.isEmpty ? leaf : destination + "/" + leaf
                    folderPath = moved + String(folderPath.dropFirst(path.count))
                }
            }
            moveFolderPath = nil
            return
        }
        guard !moveTargets.isEmpty else { return }
        let ids = moveTargets.map { $0.messageId }
        moveTargets = []
        model.moveFiles(chatId: drive.chatId, messageIds: ids, to: destination) { message in
            if let message { model.lastError = message }
        }
    }

    private var deleteTitle: String {
        if confirmDelete.count == 1, let only = confirmDelete.first {
            return "把“\(only.fileName)”移到回收站？"
        }
        return "把 \(confirmDelete.count) 个文件移到回收站？"
    }

    /// The same collapsing `IosFileGroups.normalise` does, so the view can name the group it just
    /// created without asking Kotlin for it again.
    ///
    /// Mirrored rather than round-tripped on purpose: the create call is already asynchronous, and
    /// reading back through the model would race the `refreshGroups` that follows it.
    private static func normaliseGroupPath(_ raw: String) -> String? {
        let segments = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .split(separator: "/", omittingEmptySubsequences: true)
            .map(String.init)
            .filter { $0 != "." && $0 != ".." }
        return segments.isEmpty ? nil : segments.joined(separator: "/")
    }

    private func reload() {
        nextFrom = 0
        loadMore()
        // Groups are derived from the rows this drive has, so asking the model to rebuild them
        // alongside the fetch is what makes a group created on another device appear immediately.
        model.refreshGroups(chatId: drive.chatId)
    }

    private func loadMore() {
        guard !loading else { return }
        loading = true
        // The cursor arrives with the page; the published list is what the view draws.
        model.loadFiles(chatId: drive.chatId, fromMessageId: nextFrom) {
            loading = false
            nextFrom = model.nextFrom(for: drive.chatId)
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

/// One in-flight upload: its own progress bar, its own retry, its own dismiss.
///
/// Separate from `FileRow` on purpose - a row that has not reached the server yet has no message
/// id, so it cannot live in the file list without breaking every keyed lookup there.
/// One transfer in progress, or one that stopped and says why.
///
/// The same shape as [UploadRow] on purpose: a user watching two transfers should not have to read
/// two different layouts to answer the same question - how far along, and how do I stop it.
private struct DownloadRow: View {
    let download: DownloadSnapshot
    let name: String
    /// The file row behind this transfer, when some list still holds it.
    ///
    /// Optional because a download carries only a remote id: the row must still draw after the list
    /// that started it has been walked away from, and a preview is not worth a failure there.
    let file: FileSnapshot?
    let cancel: () -> Void
    let pause: () -> Void
    let resume: () -> Void

    @EnvironmentObject private var model: AppModel
    @State private var thumb: UIImage?

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            preview
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 8) {
                    Text(name).lineLimit(1)
                    Spacer()
                    if download.isDownloading {
                        Button(action: pause) {
                            Image(systemName: "pause.circle")
                        }
                        .buttonStyle(.borderless)
                    } else if download.isPaused {
                        Button(action: resume) {
                            Image(systemName: "play.circle")
                        }
                        .buttonStyle(.borderless)
                    }
                    Button("取消", action: cancel)
                        .font(.caption)
                        .buttonStyle(.borderless)
                }
                if download.isDownloading {
                    ProgressView(value: download.fraction)
                    Text(byteText)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else if download.isPaused {
                    Text("已暂停 · \(byteText)")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else if download.isFailed {
                    Text("下载失败，可以再点一次重试。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .padding(.vertical, 2)
        .task(id: download.remoteFileId) { loadPreview() }
    }

    /// The same 40pt square the file rows use, so a transfer is recognisable at a glance.
    ///
    /// Loaded through the model rather than read from disk here: that path already answers from the
    /// thumbnail cache, falls back to Telegram's generated preview, and unseals an encrypted one.
    @ViewBuilder
    private var preview: some View {
        if let thumb {
            Image(uiImage: thumb)
                .resizable()
                .scaledToFill()
                .frame(width: 40, height: 40)
                .clipShape(RoundedRectangle(cornerRadius: 6))
        } else {
            Image(systemName: "arrow.down.circle")
                .foregroundStyle(.secondary)
                .frame(width: 40, height: 40)
        }
    }

    private func loadPreview() {
        guard thumb == nil else { return }
        let target = file ?? model.file(forRemoteId: download.remoteFileId)
        guard let target else { return }
        model.thumbnail(for: target) { data in
            guard let data, let image = UIImage(data: data) else { return }
            thumb = image
        }
    }

    private var byteText: String {
        let done = ByteCountFormatter.string(
            fromByteCount: download.transferredBytes,
            countStyle: .file
        )
        guard download.totalBytes > 0 else { return done }
        let total = ByteCountFormatter.string(
            fromByteCount: download.totalBytes,
            countStyle: .file
        )
        return "\(done) / \(total)"
    }
}

private struct UploadRow: View {
    let upload: UploadSnapshot
    @EnvironmentObject private var model: AppModel


    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: "arrow.up.circle")
                    .foregroundStyle(.secondary)
                Text(upload.fileName).lineLimit(1)
                Spacer()
                action
            }
            if upload.isUploading {
                ProgressView(value: upload.fraction)
                Text(progressText)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else if upload.isFailed {
                // The message is the reason from Kotlin, already localised where it could be.
                // It is a non-optional String, so an empty one means "no reason was reported".
                Text(upload.message.isEmpty ? "上传失败。" : upload.message)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding(.vertical, 2)
    }

    @ViewBuilder
    private var action: some View {
        if upload.isUploading {
            // Not "cancel": TDLib has no safe way to abandon a send half-way, and stopping it
            // leaves a partial file on the server. This hides the row; the transfer finishes and
            // the file still lands in the drive.
            Button("隐藏") { model.dismissUpload(upload) }
                .buttonStyle(.bordered)
        } else if upload.isFailed {
            // The picked bytes are still on disk, so retry does not need a second trip to the
            // photo picker.
            Button("重试") { model.retryUpload(upload) }
                .buttonStyle(.bordered)
            Button {
                model.dismissUpload(upload)
            } label: {
                Image(systemName: "xmark")
            }
            .buttonStyle(.borderless)
        }
    }

    private var progressText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        let sent = formatter.string(fromByteCount: upload.transferredBytes)
        guard upload.totalBytes > 0 else { return sent }
        let total = formatter.string(fromByteCount: upload.totalBytes)
        return "\(sent) / \(total)"
    }
}

private struct FileRow: View {
    let file: FileSnapshot
    /// The whole list this row belongs to, so tapping a photo can open the ones beside it.
    let siblings: [FileSnapshot]
    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?
    @State private var showingDetail = false
    @State private var showingPreview = false

    private var progress: DownloadSnapshot? {
        model.downloads.first { $0.remoteFileId == file.remoteFileId }
    }

    var body: some View {
        Button {
            // A tap opens the file, not its spec sheet: a photo should show the photo. Anything
            // that is not depictable has nowhere to be viewed, so it gets the detail sheet, which
            // is where its "open" button lives.
            if file.wantsThumbnail {
                showingPreview = true
            } else {
                showingDetail = true
            }
        } label: {
            HStack(spacing: 10) {
                preview
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Image(systemName: iconName)
                            .foregroundStyle(.secondary)
                        Text(file.fileName).lineLimit(1)
                        if file.encrypted {
                            Image(systemName: file.locked ? "lock.slash" : "lock.fill")
                                .font(.caption)
                                .foregroundStyle(file.locked ? Color.orange : Color.secondary)
                        }
                    }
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
            }
        }
        .buttonStyle(.plain)
        .padding(.vertical, 2)
        .contextMenu {
            Button {
                showingDetail = true
            } label: {
                Label("详细信息", systemImage: "info.circle")
            }
        }
        .fullScreenCover(isPresented: $showingPreview) {
            MediaPreviewView(files: siblings, start: file)
        }
        .sheet(isPresented: $showingDetail) {
            FileDetailView(file: file, thumbnail: thumbnail)
        }
        // Asked for once per row and kept, because TDLib caches the generated preview itself; a
        // second request for the same file would only cost a round trip.
        // Keyed on the local copy too: when a download lands the row comes back with a path, and
        // the preview has to be rebuilt from it - otherwise a downloaded file keeps its icon.
        .task(id: "\(file.localPath ?? "")#\(model.previewRevision)") {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            model.thumbnail(for: file) { data in
                if let data, let image = UIImage(data: data) {
                    thumbnail = image
                }
            }
        }
    }

    /// A 56pt square: the preview or an icon, so every row lines up whether or not it has one.
    @ViewBuilder
    private var preview: some View {
        Group {
            if let thumbnail {
                Image(uiImage: thumbnail)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
            } else {
                Image(systemName: iconName)
                    .font(.title3)
                    .foregroundStyle(.secondary)
            }
        }
        .frame(width: 56, height: 56)
        .background(Color.secondary.opacity(0.12))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }

    /// Photos and videos are now stored as such, so the row can say so instead of showing every
    /// entry as a generic document.
    private var iconName: String {
        let mime = file.mimeType.lowercased()
        if mime.hasPrefix("image/") { return "photo" }
        if mime.hasPrefix("video/") { return "video" }
        return "doc"
    }

    @ViewBuilder
    private var action: some View {
        if let progress {
            if progress.isCompleted {
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
            } else if progress.isDownloading {
                Button("取消") { model.cancel(file) }.buttonStyle(.bordered)
            } else if progress.isFailed {
                Button("重试") { model.download(file) }.buttonStyle(.bordered)
            } else {
                Button("下载") { model.download(file) }.buttonStyle(.bordered)
            }
        } else {
            Button("下载") { model.download(file) }.buttonStyle(.bordered)
        }
    }

    private var sizeText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: file.sizeBytes)
    }
}

/// Full metadata for one file, plus its preview when Telegram has one.
///
/// The image is whatever the row already fetched, so opening this is instant; nothing is
/// downloaded until the user asks for the file itself.
/// One cell of the large-thumbnail grid.
///
/// A sibling of [FileRow] rather than a mode inside it: a row is a horizontal strip with an action
/// button on the right, and squeezing that into a 96pt cell is what makes grid views read like a
/// squeezed list. This draws the picture big, the name under it, and keeps the same tap targets.
private struct FileTile: View {
    let file: FileSnapshot
    /// The list this tile belongs to, so a tap on a photo opens the ones beside it.
    let siblings: [FileSnapshot]
    let open: () -> Void
    let download: () -> Void
    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?
    @State private var showingPreview = false

    private var isSaved: Bool {
        if let path = file.localPath, !path.isEmpty { return true }
        return false
    }

    var body: some View {
        Button {
            if file.wantsThumbnail {
                showingPreview = true
            } else {
                open()
            }
        } label: {
                VStack(alignment: .leading, spacing: 4) {
                    // The same square the gallery uses: the thumbnail is cropped to the centre of
                    // the picture and the original ratio is kept for the viewer. The square is
                    // drawn by a flexible empty shape, not by the ZStack itself - a stack that
                    // holds a picture takes the picture's own size as ideal and the tile then
                    // spills over its neighbours.
                    Color.clear
                        .aspectRatio(1, contentMode: .fit)
                        .overlay {
                            ZStack {
                                RoundedRectangle(cornerRadius: 8)
                                    .fill(Color.secondary.opacity(0.12))
                                if let thumbnail {
                                    Image(uiImage: thumbnail)
                                        .resizable()
                                        .aspectRatio(contentMode: .fill)
                                } else {
                                    Image(systemName: isSaved ? "arrow.down.circle.fill" : "doc")
                                        .font(.title2)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                        .clipped()
                HStack(spacing: 3) {
                    if file.encrypted {
                        Image(systemName: file.locked ? "lock.slash" : "lock.fill")
                            .font(.caption2)
                            .foregroundStyle(file.locked ? Color.orange : Color.secondary)
                    }
                    Text(file.fileName)
                        .font(.caption2)
                        .lineLimit(1)
                }
            }
        }
        .buttonStyle(.plain)
        .contextMenu {
            if isSaved {
                Button(action: open) {
                    Label("打开", systemImage: "eye")
                }
            } else {
                Button(action: download) {
                    Label("下载", systemImage: "arrow.down.circle")
                }
            }
        }
        .task {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            // Same request the row makes, and TDLib serves the second one from its own cache.
            model.thumbnail(for: file) { data in
                if let data, let image = UIImage(data: data) {
                    thumbnail = image
                }
            }
        }
        .fullScreenCover(isPresented: $showingPreview) {
            MediaPreviewView(files: siblings, start: file)
        }
    }
}

struct FileDetailView: View {
    let file: FileSnapshot
    let thumbnail: UIImage?
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    /// Whether the system preview sheet is up.
    ///
    /// Only reachable once a download has finished: there is nothing to preview before then, and
    /// offering the button early would open a viewer on a path that does not exist yet.
    @State private var showingPreview = false

    /// The path the model handed back after unsealing, when it differs from the stored one.
    ///
    /// Kept separately so the preview opens the readable copy even when the row still points at a
    /// `.tde` container written by an older build.
    @State private var preparedPath: String?

    var body: some View {
        NavigationView {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if let downloadedImage {
                        // The full picture, once the file is on disk. Kept separate from the row's
                        // preview above: that one is Telegram's small preview, this is the real
                        // bytes the user just downloaded.
                        Image(uiImage: downloadedImage)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(maxWidth: .infinity)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    } else if let thumbnail {
                        Image(uiImage: thumbnail)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(maxWidth: .infinity)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    }
                    VStack(alignment: .leading, spacing: 10) {
                        detail("名称", file.fileName)
                        detail("类型", file.mimeType.isEmpty ? "未知" : file.mimeType)
                        detail("大小", sizeText)
                        detail("上传时间", dateText)
                        if file.encrypted {
                            detail("加密", file.locked ? "已加密（本机缺少密钥）" : "已加密")
                        }
                        if !file.caption.isEmpty {
                            detail("说明", file.caption)
                        }
                    }
                    Button {
                        model.download(file)
                    } label: {
                        Label(downloadedPath == nil ? "保存到本机" : "重新下载",
                              systemImage: "arrow.down.circle")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    if let downloadedPath {
                        Text("已保存到 " + downloadedPath)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                        ShareLink(item: URL(fileURLWithPath: downloadedPath)) {
                            Label("分享 / 导出", systemImage: "square.and.arrow.up")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        // The photo above is already the real file; this is for everything the app
                        // cannot draw itself - video, PDF, a document - and for a photo the user
                        // wants to zoom. A sealed file works here too: the download wrote out the
                        // decrypted bytes, so the preview never sees a container.
                        Button {
                            model.prepareView(file) { path, message in
                                if let path {
                                    preparedPath = path
                                    showingPreview = true
                                } else if let message {
                                    model.report(message)
                                }
                            }
                        } label: {
                            Label("预览打开", systemImage: "eye")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                    }
                }
                .padding()
            }
            .navigationTitle("文件详情")
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $showingPreview) {
                if let path = preparedPath ?? downloadedPath {
                    QuickLookPreview(url: URL(fileURLWithPath: path))
                        .ignoresSafeArea()
                }
            }
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }

    /// Where this file already landed, if a finished download says so.
    ///
    /// Read from the model rather than held in `@State` so reopening the sheet - or opening a
    /// second sheet for the same file - does not start out believing nothing was downloaded.
    private var downloadedPath: String? {
        // The saved copy travels with the row now, so a file downloaded in an earlier launch still
        // opens here: the live download map only knows about transfers of this session.
        if let path = file.localPath, !path.isEmpty { return path }
        // Explicit `return`: with a statement above it, a trailing expression is not implicitly
        // returned, and the getter would quietly hand back nil however the download ended.
        return model.downloads.first {
            $0.remoteFileId == file.remoteFileId && $0.isCompleted && !$0.localPath.isEmpty
        }?.localPath
    }

    /// The downloaded bytes, when they are an image this device can decode.
    ///
    /// Loading from disk each time the sheet opens is deliberate: a full-size photo held in the
    /// row's thumbnail state would keep tens of megabytes alive for as long as the list does.
    private var downloadedImage: UIImage? {
        guard file.mimeType.lowercased().hasPrefix("image/"),
              let path = downloadedPath else { return nil }
        return UIImage(contentsOfFile: path)
    }

    private func detail(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top) {
            Text(label)
                .foregroundStyle(.secondary)
                .frame(width: 68, alignment: .leading)
            Text(value)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .font(.subheadline)
    }

    private var sizeText: String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: file.sizeBytes)
    }

    /// `dateSeconds` is Telegram's unix timestamp, so it is converted here rather than formatted
    /// in Kotlin, where the locale would be ICU's rather than the device's.
    private var dateText: String {
        guard file.dateSeconds > 0 else { return "未知" }
        let date = Date(timeIntervalSince1970: TimeInterval(file.dateSeconds))
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        return formatter.string(from: date)
    }
}

extension View {
    /// The album picker, applied only where its API exists.
    ///
    /// The deployment target is iOS 16 and the sheet form of `photosPicker` arrived later, so an
    /// unguarded call would not compile for this target even though every device that runs the app
    /// in practice is far newer.
    @ViewBuilder
    func albumPicker(
        isPresented: Binding<Bool>,
        item: Binding<PhotosPickerItem?>
    ) -> some View {
        if #available(iOS 17.0, *) {
            self.photosPicker(
                isPresented: isPresented,
                selection: item,
                matching: .any(of: [.images, .videos]),
                photoLibrary: .shared()
            )
        } else {
            self
        }
    }
}
