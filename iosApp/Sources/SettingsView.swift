import SwiftUI
import Shared
import UIKit
import UniformTypeIdentifiers

/// The encryption screen.
///
/// Three things live here and they build on each other: which channel holds the key backup, the
/// switch that decides whether new uploads are sealed, and the backup itself. The backup is not an
/// optional extra - the content key is wrapped under a per-device root key, so losing the phone
/// loses the key, and every sealed file becomes permanently unreadable. That is why the channel is
/// chosen first and why the switch stays disabled until a backup exists in it.
///
/// The channel is a choice, not a discovery. An earlier build adopted whichever drive Telegram
/// reported as the storage chat, which meant the backup could land somewhere the user never picked
/// and then disappear when that drive was deleted.
struct EncryptionSettingsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    @State private var passphrase = ""
    @State private var confirmPassphrase = ""
    @State private var hint = ""
    @State private var restorePassphrase = ""
    @State private var knownHint = ""
    @State private var busy = false
    @State private var message: String?
    @State private var showingRestore = false
    @State private var showingCreate = false
    @State private var showingChannels = false
    @State private var showingImporter = false
    @State private var entries: [KeyBackupEntry] = []
    @State private var scanning = false
    @State private var exportedURL: URL?
    @State private var showingShare = false
    /// Set when the user picked a file, so the shared passphrase prompt restores from it instead of
    /// from the channel. Cleared once used.
    @State private var pendingImportPath: String?

    private var settings: SettingsSnapshot? { model.settings }

    var body: some View {
        NavigationStack {
            Form {
                if let settings {
                    channelSection(settings)
                    switches(settings)
                    keyState(settings)
        filesSection(settings)
        backupSection(settings)
        browsingSection(settings)
        identitySection()
        diagSection()
                } else {
                    Section { ProgressView() }
                }
                if let message {
                    Section {
                        Text(message).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("加密")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .task {
                model.reloadSettings()
                rescan()
            }
            .sheet(isPresented: $showingChannels) {
                ChannelPickerView(selected: settings?.backupChatId ?? 0) { chatId in
                    busy = true
                    model.setBackupChat(chatId) { error in
                        busy = false
                        message = error
                        if error == nil { rescan() }
                    }
                }
            }
            .sheet(isPresented: $showingShare) {
                if let exportedURL {
                    ShareView(url: exportedURL)
                }
            }
            .fileImporter(
                isPresented: $showingImporter,
                allowedContentTypes: [.data],
                allowsMultipleSelection: false
            ) { result in
                switch result {
                case .success(let urls):
                    guard let url = urls.first else { return }
                    importBackup(from: url)
                case .failure(let error):
                    message = error.localizedDescription
                }
            }
            .alert("创建密钥备份", isPresented: $showingCreate) {
                SecureField("口令（至少 8 位）", text: $passphrase)
                SecureField("再次输入口令", text: $confirmPassphrase)
                TextField("提示（可选，明文保存）", text: $hint)
                Button("创建") { createBackup() }
                Button("取消", role: .cancel) { clearCreateFields() }
            } message: {
                Text("这个口令是找回加密文件的唯一方式。请单独记下它——TeleDrive 不会替你保存，也不会替你找回。")
            }
            .alert("恢复密钥备份", isPresented: $showingRestore) {
                SecureField("备份口令", text: $restorePassphrase)
                Button("恢复") { restoreBackup() }
                Button("取消", role: .cancel) { restorePassphrase = "" }
            } message: {
                Text(knownHint.isEmpty
                     ? "输入创建备份时设置的口令。"
                     : "提示：" + knownHint)
            }
        }
    }

    // MARK: - Channel

    @ViewBuilder
    private func channelSection(_ settings: SettingsSnapshot) -> some View {
        Section {
            Button {
                showingChannels = true
            } label: {
                HStack {
                    Text("备份频道")
                        .foregroundStyle(.primary)
                    Spacer()
                    Text(settings.hasBackupChannel
                         ? (settings.backupChatTitle.isEmpty
                            ? "已选择（\(settings.backupChatId)）"
                            : settings.backupChatTitle)
                         : "未选择")
                        .foregroundStyle(settings.hasBackupChannel ? Color.secondary : Color.orange)
                    Image(systemName: "chevron.right")
                        .font(.footnote)
                        .foregroundStyle(.tertiary)
                }
            }
            .disabled(busy)
        } footer: {
            Text("密钥备份会保存在这个频道里。选在被删除的驱动器上会让备份一起消失，所以换驱动器前请先确认备份还在。")
        }
    }

    // MARK: - Switches

    @ViewBuilder
    private func switches(_ settings: SettingsSnapshot) -> some View {
        Section {
            Toggle(isOn: Binding(
                get: { settings.encryptFiles },
                set: { value in
                    busy = true
                    model.setEncryptFiles(value) { error in
                        busy = false
                        message = error
                    }
                }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("加密新上传的文件")
                    Text("文件在本机加密后再上传，Telegram 上只有密文。已上传的文件不受影响。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            // Disabled rather than hidden: a switch that vanishes leaves the user wondering
            // whether the feature exists at all, while a disabled one with the reason below it
            // points straight at the fix.
            .disabled(busy || !settings.keyBackupCreated || !settings.hasBackupChannel)
        } footer: {
            if !settings.hasBackupChannel {
                Text("先选择保存备份的频道。")
            } else if !settings.keyBackupCreated {
                Text("开启加密前需要先创建密钥备份：内容密钥只保存在本机，换机或重装后将无法解密已加密的文件。")
            } else if !settings.hasContentKey {
                Text("本机还没有内容密钥。请用备份口令恢复后才能打开已加密的文件。")
            }
        }
    }

    // MARK: - Key state

    /// Whether the viewer warms up the pages either side of the one on screen.
    ///
    /// On by default, because a swipe that waits is what people notice. Off is for a metered
    /// connection, where fetching a page that may never be looked at is the worse surprise.
    @ViewBuilder
    private func browsingSection(_ settings: SettingsSnapshot) -> some View {
        Section {
            Toggle(isOn: Binding(
                get: { settings.prefetchNeighbors },
                set: { value in
                    busy = true
                    model.setPrefetchNeighbors(value) { error in
                        busy = false
                        message = error
                    }
                }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("预加载相邻图片")
                    Text("看图时，顺带取当前图片左右各一张。关闭后只有正在看的那一张会下载。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .disabled(busy)
        } header: {
            Text("浏览")
        } footer: {
            Text("关闭可以省流量；滑到还没取回的文件时会显示下载提示，点了才取。")
        }
    }

    @ViewBuilder
    private func keyState(_ settings: SettingsSnapshot) -> some View {
        Section("密钥") {
            LabeledContent("密钥备份") {
                Text(settings.keyBackupCreated ? "已存在" : "未创建")
                    .foregroundStyle(settings.keyBackupCreated ? Color.green : Color.secondary)
            }
            LabeledContent("本机内容密钥") {
                Text(settings.hasContentKey ? "已就绪" : "缺失")
                    .foregroundStyle(settings.hasContentKey ? Color.green : Color.orange)
            }
            LabeledContent("提示") {
                Text(knownHint.isEmpty ? "无" : knownHint)
                    .foregroundStyle(.secondary)
            }
        }
    }

    // MARK: - Backup files found in the channel

    @ViewBuilder
    private func filesSection(_ settings: SettingsSnapshot) -> some View {
        Section {
            if scanning {
                HStack {
                    ProgressView()
                    Text("正在扫描频道…").foregroundStyle(.secondary)
                }
            } else if entries.isEmpty {
                Text(settings.hasBackupChannel ? "频道里没有找到密钥文件。" : "选择频道后可以扫描。")
                    .foregroundStyle(.secondary)
                    .font(.footnote)
            } else {
                ForEach(entries, id: \.messageId) { entry in
                    backupRow(entry)
                        // Swipe rather than an edit-mode delete: these rows live in a Form, where
                        // onDelete's index-based removal would fight the rescan that has to follow
                        // the network call anyway.
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            Button(role: .destructive) {
                                busy = true
                                model.deleteKeyBackup(chatId: entry.chatId,
                                                      messageId: entry.messageId) { error in
                                    busy = false
                                    message = error
                                    if error == nil { rescan() }
                                }
                            } label: {
                                Label("删除", systemImage: "trash")
                            }
                            .disabled(busy)
                        }
                }
            }
            Button {
                rescan()
            } label: {
                Label("重新扫描", systemImage: "arrow.clockwise")
            }
            .disabled(busy || scanning || !settings.hasBackupChannel)
        } header: {
            Text("频道里的密钥文件")
        } footer: {
            Text("上传备份前会先扫描这里，已有的文件不会被静默覆盖。多于一个时请只保留最新的那个——两个备份会让恢复取决于是哪一个先被读到。")
        }
    }

    @ViewBuilder
    private func backupRow(_ entry: KeyBackupEntry) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            HStack {
                Image(systemName: "key.horizontal")
                    .foregroundStyle(.secondary)
                Text(entry.fileName)
                    .font(.callout)
                Spacer()
                Text(byteText(entry.sizeBytes))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Text(Date(timeIntervalSince1970: TimeInterval(entry.dateSeconds)),
                 format: .dateTime.year().month().day().hour().minute())
                .font(.caption2)
                .foregroundStyle(.secondary)
            if !entry.hint.isEmpty {
                Text("提示：" + entry.hint)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
    }

    // MARK: - Actions

    @ViewBuilder
    private func backupSection(_ settings: SettingsSnapshot) -> some View {
        Section {
            Button {
                clearCreateFields()
                showingCreate = true
            } label: {
                Label(settings.keyBackupCreated ? "重新创建备份" : "创建密钥备份",
                      systemImage: "key.horizontal")
            }
            .disabled(busy || !settings.hasBackupChannel)

            Button {
                restorePassphrase = ""
                showingRestore = true
            } label: {
                Label("从频道备份恢复密钥", systemImage: "arrow.down.circle")
            }
            .disabled(busy || entries.isEmpty)

            Button {
                busy = true
                model.exportKeyBackup { path, error in
                    busy = false
                    message = error
                    if let path {
                        exportedURL = URL(fileURLWithPath: path)
                        showingShare = true
                    }
                }
            } label: {
                Label("导出密钥文件", systemImage: "square.and.arrow.up")
            }
            .disabled(busy || entries.isEmpty)

            Button {
                showingImporter = true
            } label: {
                Label("导入密钥文件", systemImage: "square.and.arrow.down")
            }
            .disabled(busy)
        } footer: {
            Text("备份是一个用口令加密的小文件。它只能恢复密钥，不能恢复文件本身——文件在 Telegram 上始终是加密的容器。导出的文件与频道里的完全相同，都可以用同一个口令打开。")
        }
    }

    /// Log export, last on the screen on purpose.
    ///
    /// It is a diagnostic tool rather than a setting: nobody opens it until something has already
    /// gone wrong, and putting it above the encryption switches would push the things the user
    /// actually came to change below the fold.
    @ViewBuilder
    /// Where the secrets that keep the account signed in actually live.
    ///
    /// Shown because "it asked me to sign in again" has several causes and the answer differs: a
    /// keychain item lost to a re-sign can be rebuilt from the container mirror, while a container
    /// lost to a re-install under a different bundle id cannot be rebuilt at all. Reading this off
    /// the device beats guessing about it.
    private func identitySection() -> some View {
        Section {
            Text(model.identityReport)
                .font(.system(.caption, design: .monospaced))
                .textSelection(.enabled)
        } header: {
            Text("本机身份")
        } footer: {
            Text("root-key 保护加密文件与登录凭据；tdlib-db-key 打开本地会话数据库；api 与手机号用于预填登录表单。每项都写进钥匙串，并在容器内留一份镜像：覆盖安装与升级都不该丢，且不使用 UserDefaults。")
        }
    }

    private func diagSection() -> some View {
        Section {
            Button {
                busy = true
                model.exportLogs { path, error in
                    busy = false
                    message = error
                    if let path {
                        exportedURL = URL(fileURLWithPath: path)
                        showingShare = true
                    }
                }
            } label: {
                Label("导出日志", systemImage: "doc.text.magnifyingglass")
            }
            .disabled(busy)
        } footer: {
            Text("日志记录了上传每一步的结果和频道返回的错误。上传没反应时先导出它——文件同时会出现在「文件」App 的 TeleDrive 目录里，可以直接分享出来。")
        }
    }

    private func rescan() {
        guard let settings, settings.hasBackupChannel else {
            entries = []
            return
        }
        scanning = true
        model.scanKeyBackups(settings.backupChatId) { found, error in
            scanning = false
            if let error { message = error }
            entries = found ?? []
            // The channel's contents decide what the switch can claim, so the snapshot is
            // refreshed from the scan rather than from the last write.
            knownHint = entries.first?.hint ?? ""
        }
    }

    private func byteText(_ bytes: Int64) -> String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: bytes)
    }

    private func clearCreateFields() {
        passphrase = ""
        confirmPassphrase = ""
        hint = ""
    }

    private func createBackup() {
        message = nil
        guard passphrase.count >= 8 else {
            message = "口令至少 8 位。"
            return
        }
        guard passphrase == confirmPassphrase else {
            message = "两次输入的口令不一致。"
            return
        }
        busy = true
        let passphraseCopy = passphrase
        let hintCopy = hint
        clearCreateFields()
        model.createKeyBackup(passphrase: passphraseCopy, hint: hintCopy) { error in
            busy = false
            message = error
            if error == nil {
                knownHint = hintCopy
                rescan()
            }
        }
    }

    private func restoreBackup() {
        message = nil
        guard !restorePassphrase.isEmpty else {
            message = "请输入备份口令。"
            return
        }
        busy = true
        let passphraseCopy = restorePassphrase
        restorePassphrase = ""
        // One prompt serves both sources: a picked file is restored from that file, everything else
        // from the channel. Telling the user which one just happened matters, because a file restore
        // does not touch the channel and will not fix a missing backup there.
        if let imported = pendingImportPath {
            pendingImportPath = nil
            model.importKeyBackup(path: imported, passphrase: passphraseCopy) { error in
                busy = false
                message = error
            }
        } else {
            model.restoreKeyBackup(passphrase: passphraseCopy) { error in
                busy = false
                message = error
            }
        }
    }

    /// Reads the blob outside the sandbox first, because the picker hands back a security-scoped
    /// URL that stops being readable once this call returns.
    private func importBackup(from url: URL) {
        message = nil
        guard url.startAccessingSecurityScopedResource() else {
            message = "无法读取所选文件。"
            return
        }
        defer { url.stopAccessingSecurityScopedResource() }
        let destination = FileManager.default.temporaryDirectory
            .appendingPathComponent("imported-keybackup.bin")
        try? FileManager.default.removeItem(at: destination)
        do {
            try FileManager.default.copyItem(at: url, to: destination)
        } catch {
            message = error.localizedDescription
            return
        }
        restorePassphrase = ""
        pendingImportPath = destination.path
        showingRestore = true
    }

    // MARK: - Channel picker

    private struct ChannelPickerView: View {
        @EnvironmentObject private var model: AppModel
        @Environment(\.dismiss) private var dismiss
        let selected: Int64
        let onPick: (Int64) -> Void

        var body: some View {
            NavigationStack {
                List {
                    if model.drives.isEmpty {
                        Text("还没有驱动器。请先在主界面创建一个，它会同时作为备份频道。")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(model.drives, id: \.chatId) { drive in
                        Button {
                            onPick(drive.chatId)
                            dismiss()
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(drive.title)
                                        .foregroundStyle(.primary)
                                    Text("\(drive.documentCount) 个文件")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if drive.chatId == selected {
                                    Image(systemName: "checkmark")
                                        .foregroundStyle(.tint)
                                }
                            }
                        }
                    }
                }
                .navigationTitle("选择备份频道")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .navigationBarLeading) {
                        Button("取消") { dismiss() }
                    }
                }
            }
        }
    }

    private struct ShareView: UIViewControllerRepresentable {
        let url: URL

        func makeUIViewController(context: Context) -> UIActivityViewController {
            UIActivityViewController(activityItems: [url], applicationActivities: nil)
        }

        func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
    }
}
