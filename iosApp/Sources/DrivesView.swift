import SwiftUI
import Shared
import PhotosUI
import UIKit

struct DrivesView: View {
    @EnvironmentObject private var model: AppModel
    @State private var creating = false
    @State private var name = ""
    @State private var showingSettings = false
    @State private var showingProxy = false
    /// The drive being renamed, held as an id so the alert can be dismissed without clearing it.
    @State private var renameTarget: DriveSnapshot?
    @State private var renameText = ""
    /// Deleting a drive removes a channel, so it goes through a confirmation rather than the
    /// swipe alone. A swipe is easy to start by accident while scrolling.
    @State private var pendingDelete: DriveSnapshot?

    var body: some View {
        List {
            Section {
                if model.drives.isEmpty {
                    Text("还没有驱动器。驱动器是 TeleDrive 用来存放文件的 Telegram 频道。")
                        .foregroundStyle(.secondary)
                }
                ForEach(model.drives, id: \.chatId) { drive in
                    NavigationLink {
                        FilesView(drive: drive)
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(drive.title)
                            Text("\(drive.documentCount) 个文件")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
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
                .onDelete { indexSet in
                    // Only the confirmation is raised here. The rows stay put until the user
                    // agrees, so a swipe that was meant as a scroll cannot delete a channel.
                    if let index = indexSet.first { pendingDelete = model.drives[index] }
                }
            } footer: {
                // Discovery now scans the account, so an empty list is a real answer, not a
                // sign that the previous channel was skipped.
                Text("下拉可重新扫描账号中的驱动器。在其他设备上创建的驱动器会自动出现。")
            }
            if let error = model.lastError {
                Section { Text(error).foregroundStyle(.red) }
            }
            Section {
                Text("版本 " + Bundle.main.versionString)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("TeleDrive")
        .refreshable { model.recountDrives() }
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    model.reloadSettings()
                    showingSettings = true
                } label: {
                    Image(systemName: "gearshape")
                }
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    model.reloadProxy()
                    showingProxy = true
                } label: {
                    // `network` rather than `globe`: this is a route to the network, not the
                    // network itself, and the two icons read as the same thing at a glance.
                    Image(systemName: "network")
                }
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    name = ""
                    creating = true
                } label: {
                    Image(systemName: "plus")
                }
            }
        }
        .sheet(isPresented: $showingSettings) {
            EncryptionSettingsView()
        }
        .sheet(isPresented: $showingProxy) {
            ProxySettingsView()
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
        .task { model.refreshDrives() }
    }

    private var deleteTitle: String {
        guard let drive = pendingDelete else { return "删除驱动器？" }
        return "删除“\(drive.title)”？"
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

struct FilesView: View {
    let drive: DriveSnapshot
    @EnvironmentObject private var model: AppModel

    @State private var nextFrom: Int64 = 0
    @State private var loading = false
    @State private var showingImporter = false
    @State private var pickingPhoto = false
    @State private var pickedItem: PhotosPickerItem?
    @State private var confirmDelete: [FileSnapshot] = []
    @State private var showingConfirmDelete = false
    /// Nil means "every file in the drive", which is how the first screen opens. A selected group
    /// filters the list instead of navigating, so the drive's other files stay one tap away.
    @State private var selectedGroup: String?
    @State private var showingNewGroup = false
    @State private var newGroupName = ""
    @State private var renameTarget: GroupSnapshot?
    @State private var renameText = ""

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

    /// The groups that are actually drawn, with anything under a collapsed parent removed.
    ///
    /// Filtered by prefix rather than by walking the tree: a nested path's every ancestor is itself
    /// a prefix of its path, so one pass over the list is enough and cannot disagree with the
    /// indentation, which is derived from the same `depth`.
    private var visibleGroups: [GroupSnapshot] {
        guard !collapsedGroups.isEmpty else { return groups }
        return groups.filter { group in
            !collapsedGroups.contains(where: { group.path.hasPrefix($0 + "/") })
        }
    }

    /// True when some group sits beneath [path].
    ///
    /// Drives the chevron: showing one on a leaf would promise a fold that does nothing.
    private func hasChildren(_ path: String) -> Bool {
        groups.contains { $0.path.hasPrefix(path + "/") }
    }

    /// The display name of the selected group, falling back to its path.
    ///
    /// A group renamed here shows the local name in the empty-state text too, so the sentence the
    /// user reads matches the row they tapped.
    private var selectedGroupName: String {
        guard let selected = selectedGroup else { return "" }
        // `first(where:)`, not `first`: the selection can outlive the group it names - a refresh
        // that drops the last file of a pinned group removes the row, and a crash here would be
        // the empty state of a screen the user is looking at.
        return groups.first(where: { $0.path == selected })?.displayName ?? selected
    }

    /// The files under the current selection.
    ///
    /// A group shows its own files and those of its subfolders: "Photos" selected must not hide
    /// "Photos/2024", or the tree would look like it had lost content two levels down.
    private var visibleFiles: [FileSnapshot] {
        guard let selected = selectedGroup else { return files }
        return files.filter { file in
            file.folderPath == selected || file.folderPath.hasPrefix(selected + "/")
        }
    }

    /// The list lives in the model, not here. An upload inserts its own row into
    /// `model.filesByChat`, and a view-owned array would never hear about it.
    private var files: [FileSnapshot] { model.files(for: drive.chatId) }

    /// Rows still in flight for this drive, newest first.
    private var uploads: [UploadSnapshot] {
        model.uploads.filter { $0.chatId == drive.chatId && !$0.isCompleted }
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
                if !groups.isEmpty {
                    Section {
                        // "全部" first, then the tree. Selecting a row filters rather than pushes:
                        // the whole drive is already loaded, so a second screen would only add a
                        // back button and a reload for the same rows.
                        GroupRow(name: "全部文件", path: nil,
                                 count: files.count,
                                 selected: selectedGroup == nil) {
                            selectedGroup = nil
                        }
                        ForEach(visibleGroups, id: \.path) { group in
                            GroupRow(name: group.displayName,
                                     path: group.path,
                                     // The subtree total, not the direct count: a folder holding
                                     // only subfolders read as 0 and looked empty, which is what
                                     // "the folder counts are wrong" meant. Kotlin Int arrives as
                                     // Int32; the row draws Int.
                                     count: Int(group.totalFileCount),
                                     depth: Int(group.depth),
                                     selected: selectedGroup == group.path,
                                     collapsible: hasChildren(group.path),
                                     collapsed: collapsedGroups.contains(group.path),
                                     toggleFold: {
                                         // A set insert/remove rather than a Bool per group: the
                                         // default has to be "open", so absence has to mean
                                         // expanded and only the closed branches are remembered.
                                         if collapsedGroups.contains(group.path) {
                                             collapsedGroups.remove(group.path)
                                         } else {
                                             collapsedGroups.insert(group.path)
                                         }
                                     }) {
                                selectedGroup = group.path
                            }
                            .contextMenu {
                                Button {
                                    renameTarget = group
                                    renameText = group.displayName
                                } label: {
                                    Label("重命名", systemImage: "pencil")
                                }
                                Button(role: .destructive) {
                                    model.deleteGroup(chatId: drive.chatId, path: group.path) { message in
                                        if let message { model.lastError = message }
                                        if selectedGroup == group.path { selectedGroup = nil }
                                    }
                                } label: {
                                    Label("删除分组", systemImage: "trash")
                                }
                            }
                        }
                    } header: {
                        HStack {
                            Text("分组")
                            Spacer()
                            Button {
                                newGroupName = ""
                                showingNewGroup = true
                            } label: {
                                Image(systemName: "folder.badge.plus")
                            }
                            .buttonStyle(.plain)
                        }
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
                        Text("分组与数量会随着读取补全，读到频道最后一条为止。")
                            .font(.caption2)
                    }
                }
                Section {
                    ForEach(visibleFiles, id: \.messageId) { file in
                        FileRow(file: file)
                            .id(file.messageId)
                            .contextMenu {
                                Button {
                                    model.download(file)
                                } label: {
                                    Label("打开 / 下载", systemImage: "arrow.down.circle")
                                }
                                Button(role: .destructive) {
                                    // Deliberately two steps. Deleting removes the message from
                                    // Telegram for every device, so a long press alone must not
                                    // be able to do it.
                                    confirmDelete = [file]
                                    showingConfirmDelete = true
                                } label: {
                                    Label("删除", systemImage: "trash")
                                }
                            }
                    }
                    if nextFrom != 0 {
                        ProgressView()
                            .frame(maxWidth: .infinity)
                            .task { loadMore() }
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
        }
        .navigationTitle(drive.title)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                // Two entry points on purpose. A single `fileImporter` can only ever open the
                // Files browser: photo-library items are not files, so the album was unreachable
                // no matter what content types were allowed.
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
        }
        .photosPicker(
            isPresented: $pickingPhoto,
            selection: $pickedItem,
            matching: .any(of: [.images, .videos]),
            photoLibrary: .shared()
        )
        .onChange(of: pickedItem) { item in
            guard let item else { return }
            pickedItem = nil
            model.upload(picked: item, to: drive, folderPath: selectedGroup ?? "") { _ in }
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
            model.upload(url, to: drive, folderPath: selectedGroup ?? "") { _ in }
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
                    title: selectedGroup == nil ? "驱动器是空的" : "这个分组是空的",
                    message: selectedGroup == nil
                        ? "在 Telegram 里往这个频道发送的文件也会显示在这里。"
                        : "上传文件到“\(selectedGroupName)”，或回到“全部文件”查看已有的文件。"
                )
            }
        }
        .alert("新建分组", isPresented: $showingNewGroup) {
            TextField("分组名称", text: $newGroupName)
            Button("创建") {
                let wanted = newGroupName.trimmingCharacters(in: .whitespacesAndNewlines)
                model.createGroup(chatId: drive.chatId, path: wanted) { message in
                    if let message {
                        model.lastError = message
                        return
                    }
                    // Follow the path the facade actually stored, which is the normalised one:
                    // Kotlin collapses doubled and trailing separators, so selecting the raw text
                    // would filter the list to nothing and look like the files had vanished.
                    if let stored = Self.normaliseGroupPath(wanted) { selectedGroup = stored }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("用 / 分隔可以建子分组，例如“照片/2024”。分组保存在文件的描述里，其他端也能看到。")
        }
        .alert("重命名分组", isPresented: Binding(
            get: { renameTarget != nil },
            set: { if !$0 { renameTarget = nil } }
        )) {
            TextField("分组名称", text: $renameText)
            Button("保存") {
                guard let target = renameTarget else { return }
                model.renameGroup(chatId: drive.chatId, path: target.path, name: renameText) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("名称只在本机生效：改写频道里的每一条消息会让文件重新排序，所以其他设备仍显示原来的名称。")
        }
        .confirmationDialog(
            deleteTitle,
            isPresented: $showingConfirmDelete,
            titleVisibility: .visible
        ) {
            Button("删除", role: .destructive) {
                model.deleteFiles(confirmDelete, chatId: drive.chatId) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("这会把文件从 Telegram 频道里永久删除，其他设备上也会消失。")
        }
    }

    private var deleteTitle: String {
        if confirmDelete.count == 1, let only = confirmDelete.first {
            return "删除“\(only.fileName)”？"
        }
        return "删除 \(confirmDelete.count) 个文件？"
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
    @EnvironmentObject private var model: AppModel
    @State private var thumbnail: UIImage?
    @State private var showingDetail = false

    private var progress: DownloadSnapshot? {
        model.downloads.first { $0.remoteFileId == file.remoteFileId }
    }

    var body: some View {
        Button {
            showingDetail = true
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
        .sheet(isPresented: $showingDetail) {
            FileDetailView(file: file, thumbnail: thumbnail)
        }
        // Asked for once per row and kept, because TDLib caches the generated preview itself; a
        // second request for the same file would only cost a round trip.
        .task {
            guard thumbnail == nil, file.wantsThumbnail else { return }
            model.thumbnail(chatId: file.chatId, messageId: file.messageId) { data in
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
private struct FileDetailView: View {
    let file: FileSnapshot
    let thumbnail: UIImage?
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    /// Whether the system preview sheet is up.
    ///
    /// Only reachable once a download has finished: there is nothing to preview before then, and
    /// offering the button early would open a viewer on a path that does not exist yet.
    @State private var showingPreview = false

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
                            showingPreview = true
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
                if let path = downloadedPath {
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
        model.downloads.first {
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
