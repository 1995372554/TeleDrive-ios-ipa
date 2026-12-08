import SwiftUI
import Shared

struct RootView: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        NavigationStack {
            content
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
            } else if auth.needsCredentials {
                PhoneEntryView()
            } else if auth.isWaitingForCode {
                CredentialFormView(
                    field: .code,
                    title: "Enter the code",
                    subtitle: auth.phoneNumber,
                    placeholder: "12345",
                    keyboard: .numberPad
                )
            } else if auth.isWaitingForEmailAddress {
                CredentialFormView(
                    field: .email,
                    title: "Your email",
                    subtitle: "Telegram asked for a login email",
                    placeholder: "you@example.com",
                    keyboard: .emailAddress
                )
            } else if auth.isWaitingForEmailCode {
                CredentialFormView(
                    field: .emailCode,
                    title: "Enter the emailed code",
                    subtitle: auth.emailPattern,
                    placeholder: "12345",
                    keyboard: .numberPad
                )
            } else if auth.isWaitingForPassword {
                CredentialFormView(
                    field: .password,
                    title: "Two-step password",
                    subtitle: auth.passwordHint.isEmpty ? "Your password" : auth.passwordHint,
                    placeholder: "Password",
                    secure: true
                )
            } else if auth.isWaitingForQrScan {
                VStack(spacing: 16) {
                    Text("Scan this from Telegram on another device")
                    Text(auth.link).font(.footnote).textSelection(.enabled)
                    Button("Use the phone number instead") { model.restart() }
                }
                .padding()
            } else if auth.isRegistrationRequired {
                VStack(spacing: 16) {
                    Image(systemName: "person.crop.circle.badge.exclamationmark")
                        .font(.largeTitle)
                        .foregroundStyle(.secondary)
                    Text("Sign up in the official Telegram app first, then come back.")
                        .multilineTextAlignment(.center)
                    Button("Check again") { model.restart() }
                }
                .padding()
            } else if auth.isFailed {
                VStack(spacing: 16) {
                    Image(systemName: "exclamationmark.triangle")
                        .font(.largeTitle)
                        .foregroundStyle(.orange)
                    Text(auth.message).multilineTextAlignment(.center)
                    Button("Start over") { model.restart() }
                }
                .padding()
            } else if auth.isTerminating {
                ProgressView("Closing…")
            } else {
                StartingDiagnosticView()
            }
        } else {
            StartingDiagnosticView()
        }
    }
}

/// Shown while sign-in has not reached any known step. Exposes the engine log in place:
/// on a device neither stdout nor the system log is reachable from outside, so the file
/// inside the container is the only witness - and reading it from Swift works even when
/// the Kotlin side died before it could report anything.
private struct StartingDiagnosticView: View {
    @EnvironmentObject private var model: AppModel
    @State private var logTail: String = "(not loaded)"
    @State private var exported: String?

    var body: some View {
        VStack(spacing: 14) {
            ProgressView("Starting…")
            if let message = model.lastError {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }
            Button("Show engine log") {
                logTail = DiagnosticLog.readTail()
            }
            Button("Export log to Files") {
                exported = DiagnosticLog.exportToDocuments()
            }
            if let exported {
                Text("Saved to " + exported)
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
            return "(log not written yet)"
        }
        let start = max(0, data.count - maxBytes)
        let slice = data.subdata(in: start..<data.count)
        return String(data: slice, encoding: .utf8) ?? "(log not utf-8)"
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
            return "Files/On My iPhone/TeleDrive/teledrive-debug.log"
        } catch {
            return "export failed: " + error.localizedDescription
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

    var body: some View {
        Form {
            Section("Telegram API") {
                TextField("api_id", text: $apiId).keyboardType(.numberPad)
                TextField("api_hash", text: $apiHash).autocorrectionDisabled()
            }
            Section("Phone number") {
                TextField("+15551234567", text: $phone).keyboardType(.phonePad)
            }
            if let error {
                Section { Text(error).foregroundStyle(.red) }
            }
            Section {
                Button(busy ? "Working…" : "Continue") { submit() }
                    .disabled(busy || apiId.isEmpty || apiHash.isEmpty || phone.isEmpty)
            }
            Section {
                Text("Get your own api_id and api_hash from my.telegram.org. TeleDrive never ships shared credentials.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("Sign in")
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
            Section {
                Button(busy ? "Checking…" : "Continue") { send() }
                    .disabled(busy || value.isEmpty)
            }
            if field == .code {
                Section {
                    Button("Resend the code") { model.resendCode() }
                }
            }
            // Without this the sign-in flow was one-way: each step replaces the previous screen
            // (the switch in RootView swaps the root view, so there is nothing for the system
            // back gesture to pop), and a wrong number or a wrong API pair left the user with no
            // way to correct it. Going back restarts the handshake on a fresh TDLib instance
            // rather than destroying it, so a session that is already authorised still comes
            // straight back and nothing on disk is lost.
            Section {
                Button(busy ? "Going back…" : "Back") {
                    busy = true
                    error = nil
                    model.restart()
                    busy = false
                }
                .disabled(busy)
            }
        }
        .navigationTitle(title)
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
