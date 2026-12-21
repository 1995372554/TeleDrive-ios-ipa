import SwiftUI
import Shared

/// The proxy screen: every saved route, one of them dialled.
///
/// Routes live in the app, not in TDLib: resetting the account wipes the session database, and a
/// route stored only there would vanish exactly when the network is blocking the user and they
/// need it most.
///
/// A list rather than one form, because the routes are not alternatives to retype: one works from
/// home, one works on a carrier network, one is a friend's server that is only up sometimes. Each
/// row can be tested on its own, and switching to it reconnects TDLib's sockets immediately - a
/// route change that waits for the next launch is a route change nobody believes took effect.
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

    /// Set while a row's activate or test request is in flight, so the row can show a spinner and
    /// the rest of the list cannot be tapped into a half-applied state.
    @State private var busyId: String?
    @State private var testingId: String?
    @State private var adding = false
    /// The row being edited. Held by id rather than by object so a reload does not leave the sheet
    /// pointing at a value that no longer exists.
    @State private var editingId: String?
    @State private var message: String?

    private var activeProfile: ProxyProfileSnapshot? {
        model.proxies.first { $0.active }
    }

    var body: some View {
        NavigationStack {
            List {
                routesSection
                actionsSection
                if let message {
                    Section { Text(message).foregroundStyle(.red) }
                }
            }
            .navigationTitle("代理")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .task { model.reloadProxyProfiles() }
            .sheet(isPresented: $adding) {
                ProxyEditorView(profile: nil)
            }
            .sheet(isPresented: Binding(
                get: { editingId != nil },
                set: { if !$0 { editingId = nil } }
            )) {
                if let id = editingId, let profile = model.proxies.first(where: { $0.id == id }) {
                    ProxyEditorView(profile: profile)
                }
            }
        }
    }

    // MARK: - Sections

    @ViewBuilder
    private var routesSection: some View {
        Section {
            if model.proxies.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("还没有保存任何代理")
                        .font(.subheadline)
                    Text("没有代理时 TeleDrive 直连 Telegram。网络连不上时再把线路加到这里。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .padding(.vertical, 4)
            } else {
                ForEach(model.proxies, id: \.id) { profile in
                    row(profile)
                }
                .onDelete(perform: delete)
            }
        } header: {
            Text("已保存的代理")
        } footer: {
            Text(activeProfile == nil
                 ? "当前是直连。点一个代理即可切换，切换会立刻重连。"
                 : "当前通过「\(activeProfile?.label ?? "")」连接。左滑可测试或删除。")
        }
    }

    private func row(_ profile: ProxyProfileSnapshot) -> some View {
        HStack(spacing: 12) {
            // The row body is its own button and the test button sits beside it, not inside it:
            // a Button nested in another Button's label does not get its own tap.
            Button {
                activate(profile)
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: profile.active ? "largecircle.fill.circle" : "circle")
                        .foregroundStyle(profile.active ? Color.accentColor : Color.secondary)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(profile.label)
                            .foregroundStyle(.primary)
                        Text(endpoint(profile))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        resultLine(profile)
                    }
                    Spacer()
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(busyId != nil || testingId != nil)

            if busyId == profile.id || testingId == profile.id {
                ProgressView()
            } else {
                // A visible way to test: the swipe action alone is easy to miss, and the
                // numbers the row shows only appear once a test has run.
                Button("测速") {
                    test(profile)
                }
                .buttonStyle(.borderless)
                .font(.caption)
                .disabled(busyId != nil || testingId != nil)
            }
        }
        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
            Button(role: .destructive) {
                delete(profile)
            } label: {
                Label("删除", systemImage: "trash")
            }
            Button {
                test(profile)
            } label: {
                Label("测试", systemImage: "bolt.horizontal")
            }
            .tint(.blue)
            Button {
                editingId = profile.id
            } label: {
                Label("编辑", systemImage: "pencil")
            }
            .tint(.orange)
        }
    }

    @ViewBuilder
    private var actionsSection: some View {
        Section {
            Button {
                adding = true
            } label: {
                Label("添加代理", systemImage: "plus.circle")
            }
            .disabled(busyId != nil)

            if activeProfile != nil {
                Button {
                    activate(nil)
                } label: {
                    Label("切换为直连", systemImage: "wifi")
                }
                .disabled(busyId != nil)
            }
        } footer: {
            Text("测试先 ping 一次量延迟，再临时切到这条线路下载几秒真实文件测速率，测完自动切回原线路；测试期间正在传输的文件会短暂中断。切换代理会立刻重连一次。")
        }
    }

    @ViewBuilder
    private func resultLine(_ profile: ProxyProfileSnapshot) -> some View {
        if testingId == profile.id {
            Text("测速中…")
                .font(.caption2)
                .foregroundStyle(.secondary)
        } else if let error = profile.error {
            Text(error)
                .font(.caption2)
                .foregroundStyle(.orange)
                .lineLimit(2)
        } else if profile.tested && profile.latencyMillis > 0 {
            Text(speedLine(profile))
                .font(.caption2)
                .foregroundStyle(.green)
        } else if profile.tested {
            Text("已测试")
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
    }

    private func speedLine(_ profile: ProxyProfileSnapshot) -> String {
        var text = "延迟 \(profile.latencyMillis) ms"
        if profile.bytesPerSecond > 0 {
            text += " · 下载 \(ByteCountFormatter.string(fromByteCount: profile.bytesPerSecond, countStyle: .file))/s"
        }
        return text
    }

    private func endpoint(_ profile: ProxyProfileSnapshot) -> String {
        let kind = ProxyEditorView.displayName(of: profile.type)
        return "\(kind) · \(profile.host):\(profile.port)"
    }

    // MARK: - Actions

    private func activate(_ profile: ProxyProfileSnapshot?) {
        message = nil
        busyId = profile?.id ?? ""
        model.activateProxyProfile(profile?.id) { error in
            busyId = nil
            message = error
        }
    }

    private func test(_ profile: ProxyProfileSnapshot) {
        message = nil
        testingId = profile.id
        model.testProxyProfile(profile.id) { error in
            testingId = nil
            if let error {
                message = error
            }
        }
    }

    private func delete(_ profile: ProxyProfileSnapshot) {
        message = nil
        busyId = profile.id
        model.deleteProxyProfile(profile.id) { error in
            busyId = nil
            message = error
        }
    }

    private func delete(at offsets: IndexSet) {
        for index in offsets {
            delete(model.proxies[index])
        }
    }
}

/// The add/edit form for one route.
///
/// This is the single-route form the screen used to be, now reachable per row. [profile] nil means
/// a new row; anything else edits that row in place, which is what keeps a name, an id and any test
/// result together across an edit.
struct ProxyEditorView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    let profile: ProxyProfileSnapshot?

    @State private var label: String
    @State private var type: String
    @State private var host: String
    @State private var port: String
    @State private var username: String
    @State private var password = ""
    @State private var secret = ""
    /// Set once the user types in a credential field, so an untouched field means "keep the stored
    /// one" instead of "erase it".
    @State private var passwordEdited = false
    @State private var secretEdited = false
    @State private var link = ""
    @State private var busy = false
    @State private var message: String?

    init(profile: ProxyProfileSnapshot?) {
        self.profile = profile
        let storedType = profile?.type ?? ""
        _label = State(initialValue: profile?.label ?? "")
        _type = State(initialValue: storedType.isEmpty ? ProxySettingsView.typeSocks5 : storedType)
        _host = State(initialValue: profile?.host ?? "")
        _port = State(initialValue: (profile?.port ?? 0) > 0 ? String(profile?.port ?? 0) : "")
        _username = State(initialValue: profile?.username ?? "")
    }

    /// The stored values decide the placeholders: an untouched password field must read "已保存"
    /// rather than look empty, or the user retypes a password that was never lost.
    private var hasStoredPassword: Bool { profile?.hasPassword ?? false }
    private var hasStoredSecret: Bool { profile?.hasSecret ?? false }

    private var isMtproto: Bool { type == ProxySettingsView.typeMtproto }

    static func displayName(of type: String) -> String {
        switch type {
        case ProxySettingsView.typeMtproto: return "MTPROTO"
        case ProxySettingsView.typeHttp: return "HTTP"
        default: return "SOCKS5"
        }
    }

    var body: some View {
        NavigationStack {
            Form {
                nameSection
                typeSection
                serverSection
                credentialSection
                linkSection
                if let message {
                    Section { Text(message).foregroundStyle(.red) }
                }
                actionSection
            }
            .navigationTitle(profile == nil ? "添加代理" : "编辑代理")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") { save() }
                        .disabled(busy
                                  || host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                                  || Int(port) == nil)
                }
            }
        }
    }

    // MARK: - Sections

    private var nameSection: some View {
        Section {
            TextField("名称（例如 家里、公司）", text: $label)
        } footer: {
            Text("名称只用于在这个列表里认出这条线路，留空会显示成地址。")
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
                SecureField(placeholder(hint: "密钥（secret）", stored: hasStoredSecret),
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
                SecureField(placeholder(hint: "密码（可选）", stored: hasStoredPassword),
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
            Text("链接只会填进上面的表单，不会立刻保存——你仍然可以改端口或凭据后再保存。")
        }
    }

    private var actionSection: some View {
        Section {
            Button {
                save()
            } label: {
                Label("保存", systemImage: "checkmark.circle")
            }
            .disabled(busy
                      || host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                      || Int(port) == nil)
        } footer: {
            Text("如果这条正是当前使用的代理，保存后会立刻重连一次，正在传输的文件会中断。")
        }
    }

    private var secretFooter: String {
        if hasStoredSecret && !secretEdited {
            return "已保存密钥。留空则继续使用它；输入新的会覆盖。"
        }
        return "密钥由代理服务商提供，通常是一长串十六进制字符。"
    }

    private func placeholder(hint: String, stored: Bool) -> String {
        stored ? "已保存，留空则不修改" : hint
    }

    // MARK: - Actions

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
        // The link carries its credentials in plaintext, so they count as freshly entered -
        // otherwise a nil would mean "keep the stored value" and the link's value would be dropped.
        secretEdited = !parsed.secret.isEmpty
        passwordEdited = !parsed.password.isEmpty
        if label.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            label = parsed.host
        }
        message = "已填入链接里的设置，确认后点「保存」。"
    }

    private func save() {
        message = nil
        guard let portValue = Int(port), (1...65535).contains(portValue) else {
            message = "端口必须是 1 到 65535 之间的数字。"
            return
        }
        busy = true
        model.saveProxyProfile(id: profile?.id,
                               label: label,
                               type: type,
                               host: host,
                               port: Int32(portValue),
                               username: username,
                               password: passwordEdited ? password : nil,
                               secret: secretEdited ? secret : nil) { error in
            busy = false
            message = error
            if error == nil {
                dismiss()
            }
        }
    }
}
