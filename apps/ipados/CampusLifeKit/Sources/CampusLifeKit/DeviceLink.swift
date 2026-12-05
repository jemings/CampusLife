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
        nil
    }

    public func linked() -> Linked? {
        nil
    }

    /// The app opened: the kept link, with the passes that run by themselves kept when there is one, so a move to
    /// another Hub cut short has a pass to finish it.
    public func opened() -> Linked? {
        nil
    }

    /// The user wrote something to send (a Mutation or a Capture): with a link, the passes run by themselves again.
    public func wrote() {

    }

    /// Pairs with the Hub at hubURL using secret, once: a second use makes the Hub revoke the Device it paired, so
    /// nothing here sends it again (D23). expectedHubID is the offer's hub_id when a QR code gave one. Throws
    /// Pairing.Refused or a HubTrouble when no Device was paired, NotKept when one was and its link cannot be kept.
    public func pair(hubURL: URL, secret: String, expectedHubID: String?, deviceName: String) throws -> Paired {
        .linked
    }

    /// The user confirmed moving to the other Hub: what waits here goes to it, and the previous Hub's data goes.
    public func confirm(_ other: OtherHub) throws {

    }

    /// Asks the Hub for another token (POST /v1/devices/me/token). Throws a HubTrouble when no answer came.
    public func reissue() throws -> Reissued {
        .notPaired
    }

    /// One sync pass with the latest link. A token the vault has replaced since the pass began is refused once the
    /// new one is used, so the pass runs once more with the new one; only a refused latest token is unauthorized.
    public func sync(allowLarge: Bool) throws -> SyncOutcome {
        .notPaired
    }
}
