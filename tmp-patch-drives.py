import re, io

path = r"iosApp/Sources/DrivesView.swift"
src = open(path, encoding="utf-8").read()

start = src.index("struct DrivesView: View {")
end = src.index("/// One row in the group list.")

new = '''struct DrivesView: View {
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
    }

    private var deleteTitle: String {
        guard let drive = pendingDelete else { return "删除驱动器？" }
        return "删除“\\(drive.title)”？"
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
        return "\\(model.drives.count) 个驱动器，\\(totalFiles) 个文件正放在你的 Telegram 里。"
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
                    Text("\\(totalFiles)")
                        .font(.system(size: 40, weight: .bold, design: .rounded))
                        .foregroundStyle(TD.onInk)
                    Text("个文件")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(TD.onInkMuted)
                }
                Text("分布在 \\(model.drives.count) 个驱动器里")
                    .font(.system(size: 12))
                    .foregroundStyle(TD.onInkMuted)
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
                ForEach(model.drives, id: \\.chatId) { drive in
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
                    Text("\\(Int(drive.documentCount)) 个文件")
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
                quickTile(icon: "arrow.up.circle.fill", title: "上传任务", detail: "\\(model.uploads.count) 条记录") {
                    showingUploads = true
                }
                quickTile(icon: "arrow.down.circle.fill", title: "已下载", detail: "\\(model.savedFiles.count) 个文件") {
                    showingSaved = true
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

'''
src = src[:start] + new + src[end:]
open(path, "w", encoding="utf-8", newline="\n").write(src)
print("ok, length", len(src))
