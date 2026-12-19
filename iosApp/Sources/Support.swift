import Foundation
import Security
import Shared

/// Resolves the three container directories TDLib and TeleDrive write into.
struct ContainerPaths {
    let documents: String
    let library: String
    let caches: String

    static func resolve() throws -> ContainerPaths {
        let fm = FileManager.default
        func url(_ directory: FileManager.SearchPathDirectory) throws -> String {
            // .applicationSupportDirectory is what survives a backup and is invisible to the
            // Files app, which is right for the session database.
            let value = try fm.url(for: directory, in: .userDomainMask, appropriateFor: nil, create: true)
            return value.path
        }
        return ContainerPaths(
            documents: try url(.documentDirectory),
            library: try url(.applicationSupportDirectory),
            caches: try url(.cachesDirectory)
        )
    }

    /// Creates every directory the Kotlin side expects.
    ///
    /// TDLib treats an unwritable `database_directory` as fatal and aborts the process rather
    /// than reporting it, so the tree has to exist before the first `setTdlibParameters`. Done
    /// here with FileManager instead of in Kotlin: Foundation already guarantees this call, and
    /// a Kotlin/Native file binding would be another signature nothing can compile on Windows.
    static func createDirectories(_ paths: [String]) throws {
        let fm = FileManager.default
        for path in paths {
            try fm.createDirectory(atPath: path, withIntermediateDirectories: true)
        }
    }
}

/// Root key for all derived keys, held in the keychain under a single account and mirrored into
/// the app container.
///
/// The key is base64 text, not bytes. Handing Kotlin a `KotlinByteArray` would mean coding against
/// its Swift initialiser and subscript, which cannot be verified without Xcode; a `String` crosses
/// the bridge as an `NSString` and cannot be got wrong.
enum KeychainStore {
    private static let service = "com.drdisagree.teledrive.ios"

    /// Every secret the app has to survive a re-install with, one keychain item each.
    ///
    /// Separate items rather than one bundle: a bundle is one `SecItemAdd` that either works or does
    /// not, and the account survives best when the item that carries it is the smallest possible. The
    /// phone number in particular is not a secret at all - it is here because it is the one field the
    /// sign-in form cannot guess.
    enum Account: String, CaseIterable {
        case rootKey = "root-key.v1"
        case databaseKey = "tdlib-db-key.v1"
        case apiId = "telegram-api-id.v1"
        case apiHash = "telegram-api-hash.v1"
        case phone = "telegram-phone.v1"
        case password = "telegram-password.v1"

        /// The mirror keeps the account name as the file name so the two copies are trivially
        /// relatable when someone has to look at them.
        var mirrorFileName: String { rawValue }

        /// Whether this value also gets a container mirror.
        ///
        /// Everything but the two-step password does: those are the values a re-signed install would
        /// otherwise lose, and the mirror is what keeps the account reachable. The password is the
        /// one exception - the keychain item is protected by the device key and a container file is
        /// not, so it stays in the keychain alone. A lost password costs one retyped line; a leaked
        /// one costs the account.
        var isMirrored: Bool { self != .password }
    }

    enum KeychainError: LocalizedError {
        case status(OSStatus)
        case mirrorUnavailable

        var errorDescription: String? {
            switch self {
            case .status(let code): return "Keychain error \(code)"
            case .mirrorUnavailable: return "容器目录不可用"
            }
        }
    }

    /// Base64 of the stored root key, or nil when nothing usable is stored.
    ///
    /// The keychain is tried first because it is the copy that survives an app update without a
    /// writable container. It is NOT enough on its own: a keychain item is bound to the signing
    /// identity that created it, so re-signing the same build with a different certificate (a
    /// side-loaded .ipa, a re-installed ad-hoc build) makes `SecItemCopyMatching` return
    /// `errSecMissingEntitlement` or nothing at all. Reading only the keychain therefore loses the
    /// key on every reinstall, which rotates the TDLib database key and forces a fresh log-in. The
    /// container mirror keeps the same key across those reinstalls, because the container is kept
    /// by the system when an app is reinstalled over itself.
    static func loadRootKey() -> String? {
        load(.rootKey)
    }

    /// Persists the key to both places, so a later reinstall can recover it from the container even
    /// when the keychain copy is unusable under the new signing identity.
    ///
    /// The mirror is written first and is the only failure that propagates: the keychain add can
    /// fail outright on a side-loaded build (no keychain-access-groups entitlement), and aborting
    /// there would be exactly the unrecoverable state this method prevents.
    static func storeRootKey(_ base64: String) throws {
        try store(base64, as: .rootKey)
    }

    /// Reads one account: keychain first, then the container mirror.
    ///
    /// Whichever copy answered is used to repair the other, so a device that has only ever had one
    /// of the two ends up with both on the next launch rather than losing the account on the launch
    /// after that.
    static func load(_ account: Account) -> String? {
        if let data = read(account), let text = String(data: data, encoding: .utf8), !text.isEmpty {
            if readMirror(account) != text { try? writeMirror(text, as: account) }
            return text
        }
        guard let text = readMirror(account), !text.isEmpty else { return nil }
        try? writeKeychain(text, as: account)
        return text
    }

    /// Writes one account to both places; only the mirror may fail loudly.
    static func store(_ value: String, as account: Account) throws {
        try writeMirror(value, as: account)
        try? writeKeychain(value, as: account)
    }

    /// Removes one account from both places.
    ///
    /// Used by "forget the saved account", which must not touch the root key: rotating that would
    /// make every file this device sealed permanently unreadable.
    static func delete(_ account: Account) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account.rawValue,
        ]
        SecItemDelete(query as CFDictionary)
        if let url = mirrorURL(account) {
            try? FileManager.default.removeItem(at: url)
        }
    }

    /// A one-line-per-account report of where each secret was found.
    ///
    /// Exists because "it asked me to sign in again" has three different causes - keychain gone,
    /// mirror gone, or both - and the three need different answers. Shown on the settings screen so
    /// the state can be read off the device instead of guessed.
    static func describe() -> String {
        Account.allCases.map { account in
            let keychain = read(account) != nil
            let mirror = readMirror(account) != nil
            let mark: String
            if keychain && mirror {
                mark = "钥匙串+镜像"
            } else if keychain {
                mark = "仅钥匙串"
            } else if mirror {
                mark = "仅镜像"
            } else {
                mark = "缺失"
            }
            return "\(account.rawValue): \(mark)"
        }
        .joined(separator: "\n")
    }

    private static func writeKeychain(_ value: String, as account: Account) throws {
        let attributes: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account.rawValue,
            // The session database key must survive a restore only on this device.
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemDelete(attributes as CFDictionary)
        var withValue = attributes
        withValue[kSecValueData as String] = Data(value.utf8)
        let status = SecItemAdd(withValue as CFDictionary, nil)
        guard status == errSecSuccess else { throw KeychainError.status(status) }
    }

    private static func read(_ account: Account) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account.rawValue,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return nil }
        return data
    }

    // MARK: - Container mirror

    /// The mirror lives next to the TDLib session database, inside Application Support.
    ///
    /// Not in Documents: the Files app can see and delete that directory, and a stray delete would
    /// reproduce the log-in reset this file exists to prevent.
    private static func mirrorURL(_ account: Account) -> URL? {
        let fm = FileManager.default
        guard let support = try? fm.url(
            for: .applicationSupportDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        ) else { return nil }
        let directory = support.appendingPathComponent("TeleDrive", isDirectory: true)
        return directory.appendingPathComponent(account.mirrorFileName, isDirectory: false)
    }

    private static func readMirror(_ account: Account) -> String? {
        guard account.isMirrored else { return nil }
        guard let url = mirrorURL(account),
              let data = try? Data(contentsOf: url),
              let text = String(data: data, encoding: .utf8) else { return nil }
        return text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func writeMirror(_ value: String, as account: Account) throws {
        guard account.isMirrored else { return }
        guard let url = mirrorURL(account) else { throw KeychainError.mirrorUnavailable }
        let fm = FileManager.default
        try fm.createDirectory(
            at: url.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        // Complete protection encrypts the file whenever the device is locked, which is the same
        // window in which the keychain item is readable, so the two copies have equal exposure.
        //
        // Exception: the phone number is not a secret and is needed on the sign-in screen, which can
        // be reached while the device is locked after a restore, so it is written with default
        // protection instead of complete.
        let protection: Data.WritingOptions = account == .phone ? [.atomic] : [.atomic, .completeFileProtection]
        try Data(value.utf8).write(to: url, options: protection)
    }
}

extension Bundle {
    var versionString: String {
        let short = infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.8.0"
        let build = infoDictionary?["CFBundleVersion"] as? String ?? "13"
        return "\(short) (\(build))"
    }
}

extension Data {
    /// The Kotlin/Native spelling of these bytes.
    ///
    /// A `ByteArray` crosses the bridge as `KotlinByteArray`, which has an index-based setter and no
    /// initialiser from `Data`, so the copy is explicit. Values are compared as bit patterns
    /// because Swift's `UInt8` and Kotlin's `Byte` are signed differently but hold the same octet.
    func kotlinByteArray() -> KotlinByteArray {
        let array = KotlinByteArray(size: Int32(count))
        for (index, byte) in enumerated() {
            array.set(index: Int32(index), value: Int8(bitPattern: byte))
        }
        return array
    }
}

/// Turns the English messages that reach the alert into Chinese.
///
/// The messages come from TDLib and the shared Kotlin layer, which do not know the UI language;
/// until the engine is localised itself the translation lives at the one place every alert reads
/// its text from (`AppModel.lastError`). A message that already holds Chinese is left alone, so
/// the wording written in the views is not re-translated. Anything unrecognised keeps the original
/// in brackets after a Chinese sentence: a screenshot of the alert then still says what failed.
enum ErrorText {
    private struct Rule {
        let needle: String
        let message: String
    }

    private static let phraseRules: [Rule] = [
        Rule(needle: "unknown remote file",
             message: "这个文件在 Telegram 上找不到了，可能已被删除，或者还没同步到这台设备。"),
        Rule(needle: "already downloading", message: "这个文件正在下载中，等它完成就好。"),
        Rule(needle: "timed out", message: "等待 Telegram 响应超时，请检查网络或代理后重试。"),
        Rule(needle: "proxy was not registered", message: "代理还没准备好，请稍后重试。"),
        Rule(needle: "telegram did not return the new drive", message: "Telegram 没有返回新建的驱动器，请重试。"),
        Rule(needle: "could not download", message: "这个文件下载失败，请稍后重试。"),
        Rule(needle: "upload produced no document", message: "上传完成，但 Telegram 没有返回文件，请重试。"),
        Rule(needle: "message has no document", message: "这条消息里没有文件。"),
        Rule(needle: "replacement upload failed", message: "替换上传失败，请稍后重试。"),
        Rule(needle: "sendmessage returned no message", message: "发送失败，请稍后重试。"),
        Rule(needle: "sendmessage returned no document", message: "发送完成，但 Telegram 没有返回文件，请重试。"),
        Rule(needle: "download finished without a path", message: "下载结束了，但没有拿到文件，请重试。"),
        Rule(needle: "the download produced no file", message: "下载没有产生文件，请重试。"),
        Rule(needle: "chat list yet", message: "Telegram 还没有把聊天列表同步过来，请稍等一会儿再试。"),
        Rule(needle: "did not reach the phone number step", message: "没有进入手机号步骤，请检查 API ID 和 API Hash 是否正确。"),
        Rule(needle: "cannot be unwrapped", message: "这台设备解不开该密钥（它属于另一台设备），请先用密钥备份恢复。"),
        Rule(needle: "offline", message: "网络不可用，请检查网络连接后重试。"),
        Rule(needle: "could not connect to the server", message: "无法连接到服务器，请检查网络或代理后重试。"),
        Rule(needle: "connection refused", message: "连接被拒绝，请检查网络或代理后重试。"),
        Rule(needle: "unable to connect", message: "无法连接到 Telegram，请检查网络或代理后重试。"),
        Rule(needle: "network connection was lost", message: "网络连接中断，请重试。"),
        Rule(needle: "cancelled", message: "操作已取消。"),
        Rule(needle: "no such upload", message: "这个上传任务已经不存在了。"),
        Rule(needle: "the key backup is larger than this device will read",
             message: "密钥备份文件比这台设备能读取的大小还大。"),
    ]

    /// TDLib error codes that reach the alert verbatim.
    private static let codeRules: [Rule] = [
        Rule(needle: "PHONE_CODE_INVALID", message: "验证码不正确。"),
        Rule(needle: "PHONE_CODE_EXPIRED", message: "验证码已过期，请重新发送。"),
        Rule(needle: "PHONE_NUMBER_INVALID", message: "手机号格式不正确。"),
        Rule(needle: "PASSWORD_HASH_INVALID", message: "密码不正确。"),
        Rule(needle: "API_ID_INVALID", message: "API ID 或 API Hash 不正确。"),
        Rule(needle: "API_ID_PUBLISHED_FLOOD", message: "这个 API ID 已被公开使用，请换一个应用自己的。"),
        Rule(needle: "AUTH_KEY_UNREGISTERED", message: "登录状态已失效，请重新登录。"),
        Rule(needle: "CHAT_NOT_FOUND", message: "找不到这个频道，驱动器可能已被删除。"),
        Rule(needle: "CHANNEL_PRIVATE", message: "这个频道是私有的，当前账号无法访问。"),
        Rule(needle: "USER_DEACTIVATED", message: "这个 Telegram 账号已被封禁或停用。"),
        Rule(needle: "FILE_ID_INVALID", message: "文件标识无效，请刷新列表后再试。"),
        Rule(needle: "FLOOD_WAIT", message: "操作太频繁，请稍等一会儿再试。"),
        Rule(needle: "CHAT_WRITE_FORBIDDEN", message: "当前账号在这个频道里没有写入权限。"),
        Rule(needle: "MESSAGE_DELETE_FORBIDDEN", message: "当前账号没有删除这条消息的权限。"),
    ]

    /// Chinese text is already what the user should see.
    static func chinese(_ raw: String) -> String {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return "操作失败，请稍后重试。" }
        if text.unicodeScalars.contains(where: { (0x4E00...0x9FFF).contains($0.value) }) {
            return text
        }

        let lowered = text.lowercased()
        if let hit = phraseRules.first(where: { lowered.contains($0.needle) }) {
            return hit.message
        }
        let upper = text.uppercased()
        if let hit = codeRules.first(where: { upper.contains($0.needle) }) {
            return hit.message
        }
        return "操作失败，请稍后重试。（\(text)）"
    }
}
