import SwiftUI
import Shared

/// The proxy screen.
///
/// A saved route has to live in the app, not in TDLib: resetting the account wipes the session
/// database, and a route stored only there would vanish exactly when the network is blocking the
/// user and they need it most.
///
/// Entering a route and dialling through it are two separate switches here, matching the JVM build.
/// A user who is temporarily on an open network can switch the route off without deleting the host
/// and password, which is the state that makes retyping a SOCKS5 credential every trip so annoying.
struct ProxySettingsView: View {
    /// The variant names, spelled out here rather than read from `ProxyPayload.companion`.
    ///
    /// Kotlin's companion constants do cross into Swift, but the spelling (`ProxyPayload.companion`)
    /// is not guaranteed stable across Kotlin releases, and these three strings are also the JSON
    /// values on disk - so duplicating them is both safer and self-documenting.
    static let typeSocks5 = "socks5"
    static let typeMtproto = "mtproto"
    static let typeHttp = "http"

    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    @State private var type: String = ProxySettingsView.typeSocks5
    @State private var host = ""
    @State private var port = ""
    @State private var username = ""
    @State private var password = ""
    @State private var secret = ""
    /// Set once the user types in a credential field, so an untouched field means "keep the stored
    /// one" instead of "erase it".
    @State private var passwordEdited = false
    @State private var secretEdited = false
    @State private var link = ""
    @State private var busy = false
    @State private var message: String?
    /// Set once the stored route has been copied into the form, so later snapshot reloads do not
    /// overwrite what the user is typing.
    @State private var loaded = false

    private var snapshot: ProxySnapshot? { model.proxy }

    private var isMtproto: Bool { type == ProxySettingsView.typeMtproto }

    var body: some View {
        NavigationStack {
            Form {
                if let snapshot, snapshot.configured {
                    statusSection(snapshot)
                }
                typeSection
                serverSection
                credentialSection
                linkSection
                if let message {
                    Section { Text(message).foregroundStyle(.red) }
                }
                actionSection
            }
            .navigationTitle("代理")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .task {
                model.reloadProxy()
                fillFromSnapshot()
            }
        }
    }

    // MARK: - Sections

    @ViewBuilder
    private func statusSection(_ snapshot: ProxySnapshot) -> some View {
        Section {
            Toggle(isOn: Binding(
                get: { model.proxy?.enabled ?? false },
                set: { value in
                    busy = true
                    model.setProxyEnabled(value) { error in
                        busy = false
                        message = error
                    }
                }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("通过代理连接")
                    Text("关闭后仍保留上面的地址与凭据，只是暂时直连。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .disabled(busy)
        } footer: {
            Text(snapshot.enabled
                 ? "当前已通过 \(snapshot.host):\(snapshot.port) 连接。"
                 : "代理已保存但未启用，当前是直连。")
        }
    }

    private var typeSection: some View {
        Section {
            Picker("类型", selection: $type) {
                Text("SOCKS5").tag(ProxySettingsView.typeSocks5)
                Text("MTPROTO").tag(ProxySettingsView.typeMtproto)
                Text("HTTP").tag(ProxySettingsView.typeHttp)
            }
            .pickerStyle(.segmented)
        } header: {
            Text("类型")
        } footer: {
            Text(isMtproto
                 ? "MTPROTO 是 Telegram 自有的代理协议，只需要服务器、端口和密钥。"
                 : "SOCKS5 和 HTTP 代理可以选择填写用户名与密码。")
        }
    }

    private var serverSection: some View {
        Section("服务器") {
            TextField("地址（例如 127.0.0.1）", text: $host)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
            TextField("端口", text: $port)
                .keyboardType(.numberPad)
        }
    }

    @ViewBuilder
    private var credentialSection: some View {
        if isMtproto {
            Section {
                SecureField(placeholder(hint: "密钥（secret）",
                                       stored: snapshot?.hasSecret ?? false),
                            text: $secret)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    // The single-argument form is what iOS 16 accepts; the two-argument
                    // `onChange(of:) { old, new in }` is iOS 17-only and would not compile here.
                    .onChange(of: secret) { newValue in
                        if !newValue.isEmpty { secretEdited = true }
                    }
            } footer: {
                Text(secretFooter)
            }
        } else {
            Section {
                TextField("用户名（可选）", text: $username)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                SecureField(placeholder(hint: "密码（可选）",
                                       stored: snapshot?.hasPassword ?? false),
                            text: $password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .onChange(of: password) { newValue in
                        if !newValue.isEmpty { passwordEdited = true }
                    }
            } footer: {
                Text("凭据只在需要时填写。留空表示沿用已保存的值，不会把它清掉。")
            }
        }
    }

    private var linkSection: some View {
        Section {
            TextField("粘贴 tg://proxy 或 t.me/proxy 链接", text: $link, axis: .vertical)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .lineLimit(1...3)
            Button {
                applyLink()
            } label: {
                Label("填入链接里的设置", systemImage: "link")
            }
            .disabled(link.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        } header: {
            Text("从链接导入")
        } footer: {
            Text("链接只会填进上面的表单，不会立刻保存——你仍然可以改端口或凭据后再按「保存并使用」。")
        }
    }

    @ViewBuilder
    private var actionSection: some View {
        Section {
            Button {
                save()
            } label: {
                Label("保存并使用", systemImage: "checkmark.circle")
            }
            .disabled(busy
                      || host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                      || Int(port) == nil)

            if snapshot?.configured == true {
                Button(role: .destructive) {
                    busy = true
                    model.clearProxy { error in
                        busy = false
                        message = error
                        if error == nil {
                            resetFields()
                            model.reloadProxy()
                        }
                    }
                } label: {
                    Label("删除代理并直连", systemImage: "trash")
                }
                .disabled(busy)
            }
        } footer: {
            Text("保存后会立刻重连一次，让新的路由生效。正在传输的文件会中断，需要重新开始。")
        }
    }

    private var secretFooter: String {
        if snapshot?.hasSecret == true && !secretEdited {
            return "已保存密钥。留空则继续使用它；输入新的会覆盖。"
        }
        return "密钥由代理服务商提供，通常是一长串十六进制字符。"
    }

    private func placeholder(hint: String, stored: Bool) -> String {
        stored ? "已保存，留空则不修改" : hint
    }

    // MARK: - Actions

    /// Copies the stored route into the form, once per open.
    ///
    /// Deliberately one-shot: re-filling on every snapshot reload would overwrite what the user is
    /// typing the moment a toggle flips.
    private func fillFromSnapshot() {
        guard !loaded, let snapshot, snapshot.configured else { return }
        loaded = true
        type = snapshot.type.isEmpty ? ProxySettingsView.typeSocks5 : snapshot.type
        host = snapshot.host
        port = snapshot.port > 0 ? String(snapshot.port) : ""
        username = snapshot.username
        password = ""
        secret = ""
        passwordEdited = false
        secretEdited = false
    }

    private func resetFields() {
        loaded = true
        type = ProxySettingsView.typeSocks5
        host = ""
        port = ""
        username = ""
        password = ""
        secret = ""
        link = ""
        passwordEdited = false
        secretEdited = false
    }

    private func applyLink() {
        message = nil
        guard let parsed = model.parseProxyLink(link) else {
            message = "无法识别这个链接。支持 tg://proxy、t.me/proxy、tg://socks 和 t.me/socks。"
            return
        }
        type = parsed.type
        host = parsed.host
        port = parsed.port > 0 ? String(parsed.port) : ""
        username = parsed.username
        password = parsed.password
        secret = parsed.secret
        loaded = true
        // The link carries its credentials in plaintext, so they count as freshly entered -
        // otherwise a nil would mean "keep the stored value" and the link's value would be dropped.
        secretEdited = !parsed.secret.isEmpty
        passwordEdited = !parsed.password.isEmpty
        message = "已填入链接里的设置，确认后点「保存并使用」。"
    }

    private func save() {
        message = nil
        guard let portValue = Int(port), (1...65535).contains(portValue) else {
            message = "端口必须是 1 到 65535 之间的数字。"
            return
        }
        busy = true
        model.saveProxy(type: type,
                        host: host,
                        port: Int32(portValue),
                        username: username,
                        password: passwordEdited ? password : nil,
                        secret: secretEdited ? secret : nil) { error in
            busy = false
            message = error
            if error == nil {
                password = ""
                secret = ""
                passwordEdited = false
                secretEdited = false
                model.reloadProxy()
            }
        }
    }
}
