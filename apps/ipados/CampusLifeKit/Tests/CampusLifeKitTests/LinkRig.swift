import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The secret item the vault keeps its record in, held in memory as Linux has no Keychain. The next writeFailures
/// writes throw failure, as a Keychain that no longer takes the item does; remove gives the next write a new item.
final class MemorySecretStore: SecretStore, @unchecked Sendable {
    static let always = Int.max
    /// errSecInteractionNotAllowed, a status the Keychain answers while it is locked.
    static let keychainFailure = SecretStoreFailure(operation: "write", status: -25308)

    private let lock = NSLock()
    private var item: Data?
    private var _writeFailures = 0
    private var _removals = 0
    var failure: any Error = MemorySecretStore.keychainFailure
    var readFailure: (any Error)?

    var data: Data? {
        get { locked { item } }
        set { locked { item = newValue } }
    }

    var writeFailures: Int {
        get { locked { _writeFailures } }
        set { locked { _writeFailures = newValue } }
    }

    var removals: Int { locked { _removals } }

    func read() throws -> Data? {
        try locked {
            if let readFailure { throw readFailure }
            return item
        }
    }

    func write(_ data: Data) throws {
        try locked {
            if _writeFailures > 0 {
                _writeFailures -= 1
                throw failure
            }
            item = data
        }
    }

    func remove() throws {
        locked {
            _removals += 1
            item = nil
        }
    }

    private func locked<T>(_ body: () throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }
}

/// A SyncSchedule that counts what it was asked.
final class RecordedSchedule: SyncSchedule, @unchecked Sendable {
    struct Counts: Hashable, CustomStringConvertible {
        var large = 0
        var stops = 0
        var syncs = 0
        var periodic = 0

        var description: String { "large \(large), stops \(stops), syncs \(syncs), periodic \(periodic)" }
    }

    private let lock = NSLock()
    private var counts = Counts()

    var asked: Counts {
        lock.lock()
        defer { lock.unlock() }
        return counts
    }

    func requestSync() { count { $0.syncs += 1 } }

    func keepPeriodic() { count { $0.periodic += 1 } }

    func requestLarge() { count { $0.large += 1 } }

    func stopUntilUserActs() { count { $0.stops += 1 } }

    private func count(_ change: (inout Counts) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        change(&counts)
    }
}

/// Requests to the second Hub's host go to second, every other one to first.
struct TwoHubs: HubTransport, @unchecked Sendable {
    let first: FakeHub
    let second: FakeHub

    func send(_ request: HubRequest) throws -> HubResponse {
        try (request.url.host == LinkRig.second.host ? second : first).send(request)
    }
}

/// A DeviceLink over a store in its own directory and a vault in memory, with a fake Hub at first and another at
/// second, as Android's LinkRig.
final class LinkRig {
    static let version = "0.1.0"
    static let secondHubID = StoreFixture.otherHubID
    static let secondEpoch = StoreFixture.epoch2
    static let secondToken = "fake-token-second"
    static let first = URL(string: "https://first.example.invalid")!
    static let second = URL(string: "https://second.example.invalid")!
    static let firstRecord = PairingVault.Record(
        hubURL: first, hubID: FakeHub.hubID, deviceID: FakeHub.deviceID, token: FakeHub.token
    )
    static let secondRecord = PairingVault.Record(
        hubURL: second, hubID: secondHubID, deviceID: FakeHub.deviceID, token: secondToken
    )
    static let firstLinked = Linked(hubURL: first, hubID: FakeHub.hubID, deviceID: FakeHub.deviceID)

    let store: StoreFixture
    let first = FakeHub()
    let second = FakeHub(hubID: LinkRig.secondHubID, epoch: LinkRig.secondEpoch)
    let schedule = RecordedSchedule()
    let secrets: MemorySecretStore
    let vault: PairingVault
    private(set) var link: DeviceLink!
    /// The titles of the Items shown each time a pass ended, as the hook after a pass saw them.
    private(set) var afterPasses: [[String]] = []

    init(secrets: MemorySecretStore = MemorySecretStore()) throws {
        store = try StoreFixture()
        second.token = Self.secondToken
        self.secrets = secrets
        vault = PairingVault(store: secrets)
        let hubs = TwoHubs(first: first, second: second)
        let sync = store.sync
        let clock = store.clock
        link = DeviceLink(
            vault: vault, store: sync, schedule: schedule, pairing: Pairing(transport: hubs),
            client: { HubClient(base: $0.url, hubID: $0.hubID, token: $0.token, transport: hubs) },
            engine: { SyncEngine(store: sync, hub: $0, appVersion: Self.version, now: { clock.now }) },
            appVersion: Self.version,
            passed: { [unowned self] in afterPasses.append((try? store.items.items().compactMap(\.title)) ?? []) }
        )
    }

    var db: StoreDatabase { store.db }
    var sync: SyncStore { store.sync }

    /// Every Outbox row, in the order the Outbox keeps them.
    func everyRow() throws -> [OutboxRow] {
        try db.outboxRows(in: TransferState.allCases)
    }

    /// An offer as the Hub's QR code holds it.
    static func offer(_ url: URL, _ hubID: String, _ secret: String = FakeHub.secret) -> String {
        #"{"hub_url":"\#(url.absoluteString)","hub_id":"\#(hubID)","secret":"\#(secret)"}"#
    }
}
