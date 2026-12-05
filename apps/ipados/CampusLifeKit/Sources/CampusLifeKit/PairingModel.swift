import Foundation
import Wire

/// What the pairing screen shows, and the work it starts through run, as Android's ui/PairingModel.kt. The work
/// belongs to the app, not to the screen: a pairing whose answer is lost leaves a Device the Hub paired that this device
/// never hears of, and its secret spent.
public final class PairingModel: @unchecked Sendable {
    public struct State: Sendable, Hashable {
        public var linked: Linked?
        public var busy: Bool
        public var notice: Notice?
        /// Mutations that go to another Hub if the user confirms moving to it; nil while no such answer is asked for.
        public var otherHub: Int64?
        /// When notice is tryLater, the minutes the Hub asked to wait.
        public var retryInMinutes: Int64?
        /// When notice is pairedNotKept, the first characters of the Device id the Hub keeps for nothing.
        public var orphanDevice: String?

        public init(
            linked: Linked? = nil, busy: Bool = false, notice: Notice? = nil, otherHub: Int64? = nil,
            retryInMinutes: Int64? = nil, orphanDevice: String? = nil
        ) {
            self.linked = linked
            self.busy = busy
            self.notice = notice
            self.otherHub = otherHub
            self.retryInMinutes = retryInMinutes
            self.orphanDevice = orphanDevice
        }
    }

    public enum Notice: Sendable, Hashable, CaseIterable {
        case notAnOffer
        case badCode
        case badAddress
        case secretSent
        case paired
        case refused
        case notReached
        case otherHubAnswered
        case failed
        case reissued
        case reissueRefused
        case reissueNotReached
        case tryLater
        /// The Hub paired this device, but the link could not be kept here: revoke that Device on the Hub, pair again.
        case pairedNotKept
    }

    private let link: DeviceLink
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let deviceName: String
    private let sent: SentSecrets
    private let now: () -> Int64
    private let lock = NSRecursiveLock()
    private var current = State()
    private var sentHere: Set<String> = []
    /// Secrets of QR codes the Hub put off: the camera keeps reading them, and only the user's next scan sends one.
    private var putOff: Set<String> = []
    private var other: DeviceLink.OtherHub?
    /// When the Hub takes a pairing again after it put one off (Retry-After), in now's milliseconds.
    private var retryAt: Int64 = 0

    /// Called with each new state, on the thread that changed it.
    public var changed: (@Sendable (State) -> Void)?

    /// run starts work off the caller's thread in the app; now is the time in milliseconds.
    public init(
        link: DeviceLink, run: @escaping (@escaping @Sendable () -> Void) -> Void, deviceName: String, sent: SentSecrets,
        now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.link = link
        self.run = run
        self.deviceName = deviceName
        self.sent = sent
        self.now = now
    }

    public var state: State {
        State()
    }

    /// Reads the link kept on this device, as the app opens.
    public func load() {

    }

    /// A QR code the camera read; it is read many times a second, and an offer's secret is sent once.
    public func scanned(_ text: String) {

    }

    public func typed(hubURL: String, code: String) {

    }

    public func confirmOtherHub() {

    }

    public func cancelOtherHub() {

    }

    /// The user tapped to scan again: a QR code the Hub put off may go once more.
    public func rescan() {

    }

    public func reissue() {

    }
}
