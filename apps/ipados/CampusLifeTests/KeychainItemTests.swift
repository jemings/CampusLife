import CampusLifeKit
import Foundation
import Security
import Testing

/// The Keychain item the vault keeps its record in, on the simulator's Keychain; Linux has none, and runs the vault
/// over an item in memory (PairingVaultTests).
struct KeychainItemTests {
    let item = KeychainItem(service: "campuslife.tests.\(UUID().uuidString)", account: "link")

    @Test func noItemReadsAsNone() throws {
        #expect(try item.read() == nil)
    }

    @Test func aWriteReadsBackAndTheNextWriteReplacesIt() throws {
        defer { try? item.remove() }

        try item.write(Data("first".utf8))
        #expect(try item.read() == Data("first".utf8))
        try item.write(Data("second".utf8))

        #expect(try item.read() == Data("second".utf8))
        #expect(try KeychainItem(service: item.service, account: item.account).read() == Data("second".utf8))
        #expect(try KeychainItem(service: item.service, account: "other").read() == nil)
    }

    @Test func aRemovedItemReadsAsNoneAndRemovingNoneIsNoFailure() throws {
        try item.write(Data("first".utf8))

        try item.remove()
        try item.remove()

        #expect(try item.read() == nil)
    }

    @Test func theItemOpensFromTheFirstUnlockAndStaysOnThisDevice() throws {
        defer { try? item.remove() }

        try item.write(Data("first".utf8))

        #expect(try accessible() == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    }

    @Test func anItemAnEarlierWriteLeftWithOtherAccessIsGivenThisAccess() throws {
        defer { try? item.remove() }
        let added = SecItemAdd([
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: item.service,
            kSecAttrAccount as String: item.account, kSecValueData as String: Data("old".utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlocked,
        ] as CFDictionary, nil)
        #expect(added == errSecSuccess)

        try item.write(Data("new".utf8))

        #expect(try item.read() == Data("new".utf8))
        #expect(try accessible() == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    }

    @Test func theVaultKeepsItsRecordInTheKeychainAcrossLaunches() throws {
        defer { try? item.remove() }
        let record = PairingVault.Record(
            hubURL: URL(string: "https://hub.example.invalid")!, hubID: "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b",
            deviceID: "5b4a3c2d-1e0f-4a9b-8c7d-6e5f4a3b2c1d", token: "fake-token"
        )

        try PairingVault(store: item).replace(record)
        try PairingVault(store: item).reissued(used: "fake-token", token: "fake-token-1")

        let relaunched = PairingVault(store: KeychainItem(service: item.service, account: item.account))
        #expect(relaunched.read()?.latest == "fake-token-1")
        try relaunched.worked("fake-token-1")
        #expect(PairingVault(store: item).read()?.token == "fake-token-1")
        #expect(PairingVault(store: item).read()?.pendingToken == nil)
    }

    private func accessible() throws -> String? {
        var found: CFTypeRef?
        let status = SecItemCopyMatching([
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: item.service,
            kSecAttrAccount as String: item.account, kSecReturnAttributes as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ] as CFDictionary, &found)
        #expect(status == errSecSuccess)
        return (found as? [String: Any])?[kSecAttrAccessible as String] as? String
    }
}
