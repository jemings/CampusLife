import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The vault over a secret item in memory, as Linux has no Keychain; case for case with Android's PairingVaultTest where
/// the item stands for its sealed file. The Keychain itself is tested on the simulator (CampusLifeTests).
struct PairingVaultTests {
    static let record = PairingVault.Record(
        hubURL: URL(string: "https://hub.example.invalid")!, hubID: "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b",
        deviceID: "5b4a3c2d-1e0f-4a9b-8c7d-6e5f4a3b2c1d", token: "fake-token"
    )

    let item = MemorySecretStore()
    var vault: PairingVault { PairingVault(store: item) }

    func pending(_ token: String) -> PairingVault.Record {
        var record = Self.record
        record.pendingToken = token
        return record
    }

    @Test func aRecordReadsBackAsWritten() throws {
        try vault.write(Self.record)
        #expect(PairingVault(store: item).read() == Self.record)

        try vault.write(pending("fake-token-1"))
        #expect(vault.read() == pending("fake-token-1"))
    }

    @Test func theItemIsTheRecordWithTheNamesAndroidKeeps() throws {
        try vault.write(pending("fake-token-1"))

        let stored = try WireJSON.decode(JSONValue.self, from: try #require(item.data))
        #expect(stored == .object([
            "hub_url": .string("https://hub.example.invalid"), "hub_id": .string(Self.record.hubID),
            "device_id": .string(Self.record.deviceID), "token": .string("fake-token"),
            "pending_token": .string("fake-token-1"),
        ]))
    }

    @Test func aRecordNamesNoTokenWhenPrinted() {
        let printed = "\(pending("fake-token-1")) \(HubLink(url: Self.record.hubURL, hubID: Self.record.hubID, token: "fake-token"))"

        #expect(!printed.contains("fake-token"))
        #expect(printed.contains(Self.record.deviceID))
    }

    @Test func noItemIsNoLink() {
        #expect(vault.read() == nil)
    }

    @Test func anItemThatIsNotARecordIsNoLink() throws {
        let texts = [
            "",
            "not json",
            #"{"hub_url":"https://hub.example.invalid","hub_id":"h","device_id":"d"}"#,
            #"{"hub_url":7,"hub_id":"h","device_id":"d","token":"t"}"#,
            #"{"hub_url":"","hub_id":"h","device_id":"d","token":"t"}"#,
        ]

        for text in texts {
            item.data = Data(text.utf8)
            #expect(vault.read() == nil, "\(text)")
        }
    }

    @Test func anItemThatCannotBeReadIsNoLink() throws {
        try vault.write(Self.record)
        item.readFailure = SecretStoreFailure(operation: "read", status: -25308)

        #expect(vault.read() == nil)
    }

    @Test func aWriteThatFailsLeavesTheRecordThereWas() throws {
        try vault.write(Self.record)
        item.writeFailures = 1

        var changed = Self.record
        changed.token = "aaaa"
        #expect(throws: SecretStoreFailure.self) { try vault.write(changed) }

        #expect(vault.read() == Self.record)
        #expect(item.removals == 0)
    }

    @Test func requestsCarryTheTokenTheHubGaveLast() {
        #expect(Self.record.latest == "fake-token")
        #expect(pending("fake-token-1").latest == "fake-token-1")
    }

    @Test func aReissuedTokenIsPendingUntilARequestWithItGoesThrough() throws {
        try vault.write(Self.record)

        try vault.reissued(used: "fake-token", token: "fake-token-1")
        #expect(vault.read() == pending("fake-token-1"))
        try vault.worked("fake-token")
        #expect(vault.read() == pending("fake-token-1"))
        try vault.worked("fake-token-1")
        var settled = Self.record
        settled.token = "fake-token-1"
        #expect(vault.read() == settled)
    }

    @Test func aReissueAskedForWithThePendingTokenMakesItTheTokenAndOnlyTheLastOneGivenIsUsed() throws {
        try vault.write(pending("fake-token-1"))

        try vault.reissued(used: "fake-token-1", token: "fake-token-2")

        #expect(vault.read() == PairingVault.Record(
            hubURL: Self.record.hubURL, hubID: Self.record.hubID, deviceID: Self.record.deviceID, token: "fake-token-1",
            pendingToken: "fake-token-2"
        ))
    }

    @Test func aReissueAskedForWithTheTokenReplacesAPendingOneNeverUsed() throws {
        try vault.write(pending("fake-token-1"))

        try vault.reissued(used: "fake-token", token: "fake-token-2")

        #expect(vault.read() == pending("fake-token-2"))
    }

    @Test func aReissueAskedForWithATokenTheRecordDoesNotHoldChangesNothing() throws {
        try vault.write(pending("fake-token-1"))

        try vault.reissued(used: "fake-token-elsewhere", token: "fake-token-2")
        try vault.worked("fake-token-elsewhere")

        #expect(vault.read() == pending("fake-token-1"))
    }

    @Test func aNewPairingWhoseItemNoLongerTakesWritesIsGivenANewItemOnce() throws {
        try vault.write(Self.record)
        item.writeFailures = 1

        try vault.replace(pending("fake-token-1"))

        #expect(item.removals == 1)
        #expect(vault.read() == pending("fake-token-1"))
    }

    @Test func aNewPairingThatFailsInTheNewItemTooThrowsAndTheRecordThereWasIsGone() throws {
        try vault.write(Self.record)
        item.writeFailures = MemorySecretStore.always

        #expect(throws: SecretStoreFailure.self) { try vault.replace(pending("fake-token-2")) }

        #expect(item.removals == 1)
        item.writeFailures = 0
        #expect(vault.read() == nil)
    }

    @Test func aTokenTheItemCannotKeepThrowsKeepsTheItemAndTheRecordThereWasStillReads() throws {
        try vault.write(pending("fake-token-1"))
        item.writeFailures = MemorySecretStore.always

        #expect(throws: SecretStoreFailure.self) { try vault.reissued(used: "fake-token", token: "fake-token-2") }
        #expect(throws: SecretStoreFailure.self) { try vault.worked("fake-token-1") }

        #expect(item.removals == 0)
        item.writeFailures = 0
        #expect(vault.read() == pending("fake-token-1"))
    }

    @Test func aWriteThatFailsForAnotherReasonKeepsTheItem() throws {
        struct Elsewhere: Error {}
        try vault.write(Self.record)
        item.failure = Elsewhere()
        item.writeFailures = 1

        #expect(throws: Elsewhere.self) { try vault.replace(pending("fake-token-1")) }

        #expect(item.removals == 0)
        #expect(vault.read() == Self.record)
    }
}
