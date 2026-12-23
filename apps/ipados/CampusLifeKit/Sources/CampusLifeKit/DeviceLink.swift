import Foundation
import Wire

/// The Hub a sync pass goes to and the token it carries.
public struct HubLink: Sendable, Hashable, CustomStringConvertible {
    public let url: URL
    public let hubID: String
    public let token: String

    public init(url: URL, hubID: String, token: String) {
        self.url = url
        self.hubID = hubID
        self.token = token
    }

    public var description: String { "HubLink(url: \(url), hubID: \(hubID))" }
}

/// The Hub this device is paired with, as the pairing screen shows it.
public struct Linked: Sendable, Hashable {
    public let hubURL: URL
    public let hubID: String
    public let deviceID: String

    public init(hubURL: URL, hubID: String, deviceID: String) {
        self.hubURL = hubURL
        self.hubID = hubID
        self.deviceID = deviceID
    }
}

/// When sync passes run, as Android's sync/SyncSchedule.
public protocol SyncSchedule: Sendable {
    /// A pass soon.
    func requestSync()
    /// Passes run by themselves again, as after the user paired.
    func keepPeriodic()
    /// Blobs over SyncEngine.largeBlobBytes wait: a pass once the network is not expensive (D7).
    func requestLarge()
    /// The pass needs the user or a newer token: no pass runs by itself until the app or the user asks for one.
    func stopUntilUserActs()
}

/// This device's link with its Hub: pairing, the token, and the sync passes that use them (D23), as Android's
/// link/DeviceLink.kt. A pass and a change of the link run one at a time, so no pass sends with a link other than the
/// one it started with. passed runs after each pass, whatever its outcome, as the cache it pulled into may have changed.
public final class DeviceLink: @unchecked Sendable {
    /// How a pairing ended.
    public enum Paired: Sendable, Hashable {
        /// The link is kept and passes run again.
        case linked
        /// The Hub that answered is not the one the store synced with, and nothing changed: confirm moves to it.
        case otherHub(OtherHub)
    }

    /// A pairing with a Hub other than the one the store synced with: unsent Mutations go to it if the user confirms.
    /// Dropping this leaves the new Hub a Device it never hears from again.
    public struct OtherHub: Sendable, Hashable {
        public let unsent: Int64
        let record: PairingVault.Record
    }

    /// The Hub paired a Device, and its token could not be kept here, not even in a new item: the Hub keeps a Device
    /// this device never uses, for the user to revoke there (#3 PR8 decision Q2).
    public struct NotKept: Error, Sendable, Hashable {
        public let deviceID: String
        public let cause: String
    }

    /// How a token reissue ended.
    public enum Reissued: Sendable, Hashable {
        /// The new token is the one passes carry from now on.
        case done
        case notPaired
        case refused(status: Int, code: ErrorCode?)
    }

    private let vault: PairingVault
    private let store: SyncStore
    private let schedule: any SyncSchedule
    private let pairing: Pairing
    private let client: (HubLink) -> HubClient
    private let engine: (HubClient) -> SyncEngine
    private let appVersion: String
    private let passed: () -> Void
    private let lock = NSRecursiveLock()
    private var cached: (link: HubLink, engine: SyncEngine)?

    public init(
        vault: PairingVault, store: SyncStore, schedule: any SyncSchedule, pairing: Pairing,
        client: @escaping (HubLink) -> HubClient, engine: @escaping (HubClient) -> SyncEngine, appVersion: String,
        passed: @escaping () -> Void = {}
    ) {
        self.vault = vault
        self.store = store
        self.schedule = schedule
        self.pairing = pairing
        self.client = client
        self.engine = engine
        self.appVersion = appVersion
        self.passed = passed
    }

    /// The Hub and token the next pass uses; nil before pairing.
    public func current() -> HubLink? {
        vault.read().map { HubLink(url: $0.hubURL, hubID: $0.hubID, token: $0.latest) }
    }

    public func linked() -> Linked? {
        vault.read().map { Linked(hubURL: $0.hubURL, hubID: $0.hubID, deviceID: $0.deviceID) }
    }

    /// The app opened: the kept link, with the passes that run by themselves kept when there is one, so a move to
    /// another Hub cut short has a pass to finish it.
    public func opened() -> Linked? {
        let linked = linked()
        if linked != nil {
            schedule.keepPeriodic()
        }
        return linked
    }

    /// The cached rows of entities as the Hub last sent them, read between passes: the store's connection is the
    /// pass's while one runs.
    public func cached(_ entities: [String]) throws -> [CachedRow] {
        lock.lock()
        defer { lock.unlock() }
        return try store.cached(entities)
    }

    /// The rows the shelf is read from (SyncStore.shelfRows), read between passes as cached is.
    public func shelfRows() throws -> [CachedRow] {
        lock.lock()
        defer { lock.unlock() }
        return try store.shelfRows()
    }

    /// Runs body while no pass runs, as a screen's reads and writes of the store do: the store's connection is the
    /// pass's while one runs.
    public func betweenPasses<T>(_ body: () throws -> T) throws -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }

    /// Runs body unless a pass runs or another holds the store, and never waits for one; nil then.
    public func ifBetweenPasses<T>(_ body: () throws -> T) throws -> T? {
        guard lock.try() else { return nil }
        defer { lock.unlock() }
        return try body()
    }

    /// The user wrote something to send (a Mutation or a Capture): with a link, the passes run by themselves again.
    public func wrote() {
        if linked() != nil {
            startPasses()
        }
    }

    /// Pairs with the Hub at hubURL using secret, once: a second use makes the Hub revoke the Device it paired, so
    /// nothing here sends it again (D23). expectedHubID is the offer's hub_id when a QR code gave one. Throws
    /// Pairing.Refused or a HubTrouble when no Device was paired, NotKept when one was and its link cannot be kept.
    public func pair(hubURL: URL, secret: String, expectedHubID: String?, deviceName: String) throws -> Paired {
        let request = PairRequest(secret: secret, platform: .ipados, deviceName: deviceName, appVersion: appVersion)
        let paired = try pairing.pair(hubURL: hubURL, request: request, expectedHubID: expectedHubID)
        let record = PairingVault.Record(hubURL: hubURL, hubID: paired.hubID, deviceID: paired.deviceID, token: paired.token)
        lock.lock()
        defer { lock.unlock() }
        if let standing = try store.standing(), standing.hubID != record.hubID {
            let backlog = try store.backlog()
            return .otherHub(OtherHub(unsent: backlog.pendingMutations + backlog.rejectedMutations, record: record))
        }
        try keep(record)
        return .linked
    }

    /// The user confirmed moving to the other Hub: what waits here goes to it, and the previous Hub's data goes.
    public func confirm(_ other: OtherHub) throws {
        lock.lock()
        defer { lock.unlock() }
        try keep(other.record)
    }

    /// Asks the Hub for another token (POST /v1/devices/me/token). Throws a HubTrouble when no answer came.
    public func reissue() throws -> Reissued {
        guard let link = current() else { return .notPaired }
        switch try client(link).reissue() {
        case .ok(let issued):
            try vault.reissued(used: link.token, token: issued.token)
            startPasses()
            return .done
        case .refused(let refused):
            return .refused(status: refused.status, code: refused.code)
        }
    }

    /// One sync pass with the latest link. A token the vault has replaced since the pass began is refused once the
    /// new one is used, so the pass runs once more with the new one; only a refused latest token is unauthorized.
    /// stopping: as SyncEngine.run takes it.
    public func sync(allowLarge: Bool, stopping: @escaping () -> Bool = { false }) throws -> SyncOutcome {
        lock.lock()
        defer { lock.unlock() }
        guard let record = vault.read() else { return .notPaired }
        try settle(record)
        var link = HubLink(url: record.hubURL, hubID: record.hubID, token: record.latest)
        var outcome = try engineFor(link).run(allowLarge: allowLarge, stopping: stopping)
        if outcome == .unauthorized, let latest = current(), latest.token != link.token {
            link = latest
            outcome = try engineFor(link).run(allowLarge: allowLarge, stopping: stopping)
        }
        if case .synced = outcome {
            try vault.worked(link.token)
        }
        passed()
        return outcome
    }

    /// Holding lock. Throws NotKept when the vault cannot keep record: the Hub paired a Device for nothing.
    private func keep(_ record: PairingVault.Record) throws {
        do {
            try vault.replace(record)
        } catch {
            throw NotKept(deviceID: record.deviceID, cause: "\(error)")
        }
        try settle(record)
        try store.resume()
        startPasses()
    }

    /// The vault names a Hub other than the one the store synced with only once the user confirmed moving to it, so
    /// the store follows; this also finishes a move whose process died between writing the vault and the store.
    private func settle(_ record: PairingVault.Record) throws {
        guard let standing = try store.standing() else { return }
        if standing.hubID != record.hubID {
            try store.changeHub()
        }
    }

    /// The user acted: a failed pass may have stopped the passes that run by themselves.
    private func startPasses() {
        schedule.keepPeriodic()
        schedule.requestSync()
    }

    private func engineFor(_ link: HubLink) -> SyncEngine {
        if let cached, cached.link == link { return cached.engine }
        let made = engine(client(link))
        cached = (link: link, engine: made)
        return made
    }
}
