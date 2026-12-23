import SwiftUI
import Shared

struct RootView: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        if let auth = model.auth, auth.isReady {
            MainTabsView()
        } else {
            NavigationStack {
                content
            }
        }
    }

    /// Screen selection reads the Boolean flags on `AuthSnapshot` rather than switching on its
    /// `status` enum. A Kotlin enum reaches Swift as a plain class, so Swift cannot prove a switch
    /// over it is exhaustive and rejects one without a `default` branch. Booleans dodge that
    /// entirely and keep the intent obvious.
    @ViewBuilder
    private var content: some View {
        if let auth = model.auth {
            if auth.isReady {
                DrivesView()
            } else if auth.isUninitialized && model.hasSavedAccount {
                // TDLib has not reported a state yet and this device already holds an account:
                // that is a restore in progress, not a sign-out. Showing the sign-in form here
                // is what made every relaunch open on "登录" until the session came back, and the
                // diagnostic page would still flash for the moment before TDLib reports a state,
                // so the launch screen's own blank background is held until the tabs are ready.
                Color(.systemBackground).ignoresSafeArea()
            } else if auth.needsCredentials {
                PhoneEntryView()
            } else if auth.isWaitingForCode {
                CredentialFormView(
                    field: .code,
                    title: "输入验证码",
                    subtitle: auth.phoneNumber,
                    placeholder: "12345",
                    keyboard: .numberPad
                )
            } else if auth.isWaitingForEmailAddress {
                CredentialFormView(
                    field: .email,
                    title: "你的邮箱",
                    subtitle: "Telegram 要求填写登录邮箱",
                    placeholder: "you@example.com",
                    keyboard: .emailAddress
                )
            } else if auth.isWaitingForEmailCode {
                CredentialFormView(
                    field: .emailCode,
                    title: "输入邮件中的验证码",
                    subtitle: auth.emailPattern,
                    placeholder: "12345",
                    keyboard: .numberPad
                )
            } else if auth.isWaitingForPassword {
                CredentialFormView(
                    field: .password,
                    title: "两步验证密码",
                    subtitle: auth.passwordHint.isEmpty ? "请输入密码" : auth.passwordHint,
                    placeholder: "密码",
                    secure: true
                )
            } else if auth.isWaitingForQrScan {
                VStack(spacing: 16) {
                    Text("用另一台设备上的 Telegram 扫描")
                    Text(auth.link).font(.footnote).textSelection(.enabled)
                    Button("改用手机号登录") { model.restart() }
                }
                .padding()
            } else if auth.isRegistrationRequired {
                VStack(spacing: 16) {
                    Image(systemName: "person.crop.circle.badge.exclamationmark")
                        .font(.largeTitle)
                        .foregroundStyle(.secondary)
                    Text("请先在官方 Telegram 客户端完成注册，再回到这里。")
                        .multilineTextAlignment(.center)
                    Button("重新检查") { model.restart() }
                }
                .padding()
            } else if auth.isFailed {
                VStack(spacing: 16) {
                    Image(systemName: "exclamationmark.triangle")
                        .font(.largeTitle)
                        .foregroundStyle(.orange)
                    Text(auth.message).multilineTextAlignment(.center)
                    Button("重新开始") { model.restart() }
                }
                .padding()
            } else if auth.isTerminating {
                ProgressView("正在关闭…")
            } else {
                StartingDiagnosticView()
            }
        } else if model.lastError != nil {
            // The facade could not be built at all (missing container, unwritable directory).
            // That is the one startup failure worth showing with its log attached.
            StartingDiagnosticView()
        } else {
            // First frame of a launch, before `AppModel.start()` has read anything: holding the
            // launch screen's backdrop keeps this moment invisible.
            Color(.systemBackground).ignoresSafeArea()
        }
    }
}

/// Shown while sign-in has not reached any known step. Exposes the engine log in place:
/// on a device neither stdout nor the system log is reachable from outside, so the file
/// inside the container is the only witness - and reading it from Swift works even when
/// the Kotlin side died before it could report anything.
private struct StartingDiagnosticView: View {
    @EnvironmentObject private var model: AppModel
    @State private var logTail: String = "(尚未读取)"
    @State private var exported: String?

    var body: some View {
        VStack(spacing: 14) {
            ProgressView(model.hasSavedAccount ? "正在恢复会话…" : "正在启动…")
            Text("版本 " + Bundle.main.versionString)
                .font(.caption2)
                .foregroundStyle(.secondary)
            if let message = model.lastError {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }
            Button("查看引擎日志") {
                logTail = DiagnosticLog.readTail()
            }
            Button("导出日志到“文件”") {
                exported = DiagnosticLog.exportToDocuments()
            }
            if let exported {
                Text("已保存到 " + exported)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }
            ScrollView {
                Text(logTail)
                    .font(.system(size: 11, design: .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .textSelection(.enabled)
            }
            .frame(maxHeight: 260)
            .background(Color(.systemGray6))
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .padding(.horizontal)
        }
        .padding()
    }
}

/// Reads and exports the TDLib engine log without going through the facade.
private enum DiagnosticLog {
    private static var logURL: URL? {
        let fm = FileManager.default
        guard let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else {
            return nil
        }
        return support.appendingPathComponent("TeleDrive/logs/teledrive.log")
    }

    /// Last few kilobytes, sized to stay readable on screen while still covering the
    /// interesting exchange.
    static func readTail(maxBytes: Int = 6 * 1024) -> String {
        guard let url = logURL, let data = try? Data(contentsOf: url) else {
            return "(日志尚未写入)"
        }
        let start = max(0, data.count - maxBytes)
        let slice = data.subdata(in: start..<data.count)
        return String(data: slice, encoding: .utf8) ?? "(日志不是 UTF-8)"
    }

    /// Copies the log into Documents, which the Files app exposes (UIFileSharingEnabled).
    static func exportToDocuments() -> String? {
        guard let url = logURL,
              let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return nil
        }
        let target = docs.appendingPathComponent("teledrive-debug.log")
        do {
            let data = try Data(contentsOf: url)
            try data.write(to: target, options: .atomic)
            return "文件 App / 我的 iPhone / TeleDrive / teledrive-debug.log"
        } catch {
            return "导出失败：" + error.localizedDescription
        }
    }
}

private struct PhoneEntryView: View {
    @EnvironmentObject private var model: AppModel
    @State private var apiId = ""
    @State private var apiHash = ""
    @State private var phone = ""
    @State private var error: String?
    @State private var busy = false
    @State private var usingSaved = false

    var body: some View {
        Form {
            // Offered, never applied: this phone may be signing into a second account, and a form
            // that arrives already filled in makes "wrong account" an easy mistake that stays
            // invisible until Telegram accepts it. One tap fills everything for the common case.
            if let saved = model.savedIdentity, !usingSaved {
                Section {
                    Button {
                        apiId = saved.apiId
                        apiHash = saved.apiHash
                        phone = saved.phone.isEmpty ? model.rememberedPhone : saved.phone
                        usingSaved = true
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: "person.crop.circle.badge.checkmark")
                            VStack(alignment: .leading, spacing: 2) {
                                Text("使用已保存的账号登录")
                                Text(saved.summary)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    Button("清除已保存的账号", role: .destructive) {
                        model.forgetSavedAccount()
                    }
                } header: {
                    Text("已保存的账号")
                } footer: {
                    Text("填入后仍然可以修改。验证码不保存，每次登录都要重新输入。")
                        .font(.caption2)
                }
            }
            Section("Telegram API") {
                TextField("api_id", text: $apiId).keyboardType(.numberPad)
                TextField("api_hash", text: $apiHash).autocorrectionDisabled()
            }
            Section("手机号") {
                TextField("+8613800138000", text: $phone).keyboardType(.phonePad)
            }
            if let error {
                Section { Text(error).foregroundStyle(.red) }
            }
            Section {
                Button(busy ? "处理中…" : "继续") { submit() }
                    .disabled(busy || apiId.isEmpty || apiHash.isEmpty || phone.isEmpty)
            }
            Section {
                Text("api_id 和 api_hash 需要你自己在 my.telegram.org 申请。TeleDrive 不内置任何公共凭据。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                Text("版本 " + Bundle.main.versionString)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("登录")
    }

    private func submit() {
        busy = true
        error = nil
        model.submitCredentials(apiId: apiId, apiHash: apiHash) { failure in
            if let failure {
                busy = false
                error = failure
                return
            }
            model.submitPhone(phone) { failure in
                busy = false
                error = failure
            }
        }
    }
}

/// Which credential Telegram is currently waiting for.
///
/// The view picks the model call from this instead of storing a closure: an `@escaping` function
/// cannot be a stored property type in Swift, and every Kotlin callback parameter is escaping.
private enum CredentialField {
    case code
    case email
    case emailCode
    case password
}

private struct CredentialFormView: View {
    let field: CredentialField
    let title: String
    let subtitle: String
    let placeholder: String
    var keyboard: UIKeyboardType = .default
    var secure = false

    @EnvironmentObject private var model: AppModel
    @State private var value = ""
    @State private var error: String?
    @State private var notice: String?
    @State private var busy = false

    var body: some View {
        Form {
            Section {
                if !subtitle.isEmpty {
                    Text(subtitle).font(.footnote).foregroundStyle(.secondary)
                }
                if secure {
                    SecureField(placeholder, text: $value)
                } else {
                    TextField(placeholder, text: $value).keyboardType(keyboard)
                }
            }
            if let error {
                Section { Text(error).foregroundStyle(.red) }
            }
            if let notice {
                Section {
                    Text(notice).font(.footnote).foregroundStyle(.secondary)
                }
            }
            Section {
                Button(busy ? "校验中…" : "继续") { send() }
                    .disabled(busy || value.isEmpty)
            }
            if field == .code {
                Section {
                    Button("重新发送验证码") {
                        notice = "正在请求…"
                        model.resendCode { failure in
                            // Telegram's answer is the useful part: FLOOD_WAIT carries the seconds
                            // left, and a silent button is what made this look broken.
                            notice = failure.map { "发送失败：\($0)" } ?? "已请求重新发送，请查收。"
                        }
                    }
                } footer: {
                    Text("收不到就再点一次；Telegram 限制频率时会在这里说明还要等多久。")
                        .font(.caption2)
                }
            }
            // Without this the sign-in flow was one-way: each step replaces the previous screen
            // (the switch in RootView swaps the root view, so there is nothing for the system
            // back gesture to pop), and a wrong number or a wrong API pair left the user with no
            // way to correct it. Going back restarts the handshake on a fresh TDLib instance
            // rather than destroying it, so a session that is already authorised still comes
            // straight back and nothing on disk is lost.
            Section {
                Button("返回上一步") {
                    busy = true
                    error = nil
                    notice = nil
                    model.restart { failure in
                        busy = false
                        error = failure
                    }
                }
                .disabled(busy)
            } footer: {
                Text("重新开始握手；已经登录的会话不会因此丢失。")
                    .font(.caption2)
            }
        }
        .navigationTitle(title)
        .task {
            // Only the two-step password: the code that arrives by SMS is never stored, so there is
            // nothing to fill in for it. The note stays visible so a filled field is never silent.
            if field == .password, value.isEmpty, let saved = KeychainStore.load(.password) {
                value = saved
                notice = "已填入这台设备保存的密码，可以直接继续。"
            }
        }
    }

    private func send() {
        busy = true
        error = nil

        let completion: (String?) -> Void = { failure in
            busy = false
            error = failure
        }

        switch field {
        case .code: model.submitCode(value, done: completion)
        case .email: model.submitEmail(value, done: completion)
        case .emailCode: model.submitEmailCode(value, done: completion)
        case .password: model.submitPassword(value, done: completion)
        }
    }
}
