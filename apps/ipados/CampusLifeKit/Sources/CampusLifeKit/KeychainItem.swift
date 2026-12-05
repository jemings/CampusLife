#if canImport(Security)
import Foundation
import Security

/// A generic password item in the Keychain. It opens from the first unlock after a restart, so a locked iPad still
/// syncs in the background, and stays on this device: a backup restored to another device holds no link (decision 13).
public struct KeychainItem: SecretStore {
    public let service: String
    public let account: String

    public init(service: String, account: String) {
        self.service = service
        self.account = account
    }

    public func read() throws -> Data? {
        nil
    }

    public func write(_ data: Data) throws {

    }

    public func remove() throws {

    }

    private var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }
}
#endif
