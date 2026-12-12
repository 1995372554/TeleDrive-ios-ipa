import SwiftUI
import Shared

/// The encryption screen.
///
/// Two things live here and they are almost the same thing: the switch that decides whether new
/// uploads are sealed, and the passphrase backup that makes sealing safe to switch on. The backup
/// is not an optional extra - the content key is wrapped under a per-device root key, so losing the
/// phone loses the key, and every sealed file becomes permanently unreadable. That is why the
/// switch is disabled until a backup exists, and why the sheet says so rather than letting the tap
/// fail.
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

    private var settings: SettingsSnapshot? { model.settings }

    var body: some View {
        NavigationStack {
            Form {
                if let settings {
                    switches(settings)
                    keyState(settings)
                    backupSection(settings)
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
                model.loadKeyBackupHint { hint, error in
                    if let error { message = error } else { knownHint = hint ?? "" }
                }
            }
            .alert("创建密钥备份", isPresented: $showingCreate) {
                SecureField("口令（至少 12 位）", text: $passphrase)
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
            .disabled(busy || !settings.keyBackupCreated)

            Toggle(isOn: Binding(
                get: { settings.encryptThumbnails },
                set: { value in
                    busy = true
                    model.setEncryptThumbnails(value) { error in
                        busy = false
                        message = error
                    }
                }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("同时加密缩略图")
                    Text("关闭时缩略图仍以明文发送，照片内容可能从预览推断出来。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .disabled(busy || !settings.encryptFiles)
        } footer: {
            if !settings.keyBackupCreated {
                Text("开启加密前需要先创建密钥备份：内容密钥只保存在本机，换机或重装后将无法解密已加密的文件。")
            } else if !settings.hasContentKey {
                Text("本机还没有内容密钥。请用备份口令恢复后才能打开已加密的文件。")
            }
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
            .disabled(busy)

            Button {
                restorePassphrase = ""
                showingRestore = true
            } label: {
                Label("从备份恢复密钥", systemImage: "arrow.down.circle")
            }
            .disabled(busy || !settings.keyBackupCreated)
        } footer: {
            Text("备份是一个用口令加密的小文件，保存在你的驱动器里。它只能恢复密钥，不能恢复文件本身——文件在 Telegram 上始终是加密的容器。")
        }
    }

    private func clearCreateFields() {
        passphrase = ""
        confirmPassphrase = ""
        hint = ""
    }

    private func createBackup() {
        message = nil
        guard passphrase.count >= 12 else {
            message = "口令至少 12 位。"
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
                model.loadKeyBackupHint { value, _ in knownHint = value ?? "" }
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
        model.restoreKeyBackup(passphrase: passphraseCopy) { error in
            busy = false
            message = error
        }
    }
}
