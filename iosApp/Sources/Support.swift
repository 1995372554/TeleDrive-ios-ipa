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

/// Root key for all derived keys, held in the keychain under a single account.
///
/// The key is base64 text, not bytes. Handing Kotlin a `KotlinByteArray` would mean coding against
/// its Swift initialiser and subscript, which cannot be verified without Xcode; a `String` crosses
/// the bridge as an `NSString` and cannot be got wrong.
enum KeychainStore {
    private static let service = "com.drdisagree.teledrive.ios"
    private static let account = "root-key.v1"

    enum KeychainError: LocalizedError {
        case status(OSStatus)

        var errorDescription: String? {
            switch self {
            case .status(let code): return "Keychain error \(code)"
            }
        }
    }

    /// Base64 of the stored root key, or nil when nothing usable is stored.
    static func loadRootKey() -> String? {
        guard let data = read() else { return nil }
        return String(data: data, encoding: .utf8)
    }

    /// Persists the key. Called at launch with a freshly minted value and again whenever the
    /// facade reports that it had to replace an unreadable one.
    static func storeRootKey(_ base64: String) throws {
        let attributes: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            // The session database key must survive a restore only on this device.
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemDelete(attributes as CFDictionary)
        var withValue = attributes
        withValue[kSecValueData as String] = Data(base64.utf8)
        let status = SecItemAdd(withValue as CFDictionary, nil)
        guard status == errSecSuccess else { throw KeychainError.status(status) }
    }

    private static func read() -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return nil }
        return data
    }
}

extension Bundle {
    var versionString: String {
        let short = infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.6.0"
        let build = infoDictionary?["CFBundleVersion"] as? String ?? "11"
        return "\(short) (\(build))"
    }
}
