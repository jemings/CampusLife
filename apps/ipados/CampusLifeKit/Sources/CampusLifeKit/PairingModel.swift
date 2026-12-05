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
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Reads the link kept on this device, as the app opens.
    public func load() {
        run { [self] in
            let linked = link.opened()
            update { $0.linked = linked }
        }
    }

    /// A QR code the camera read; it is read many times a second, and an offer's secret is sent once.
    public func scanned(_ text: String) {
        if waiting() { return }
        guard let offer = PairingInput.offer(text), let url = URL(string: offer.hubURL) else { return note(.notAnOffer) }
        start(url, offer.secret, offer.hubID, quiet: true)
    }

    public func typed(hubURL: String, code: String) {
        guard let secret = PairingInput.secret(code) else { return note(.badCode) }
        guard let url = PairingInput.hubURL(hubURL) else { return note(.badAddress) }
        start(url, secret, nil, quiet: false)
    }

    public func confirmOtherHub() {
        lock.lock()
        let chosen = other
        other = nil
        if chosen != nil {
            update {
                $0.busy = true
                $0.otherHub = nil
            }
        }
        lock.unlock()
        guard let chosen else { return }
        finish { [self] in
            do {
                try link.confirm(chosen)
                return .paired
            } catch let notKept as DeviceLink.NotKept {
                return self.notKept(notKept)
            }
        }
    }

    public func cancelOtherHub() {
        lock.lock()
        defer { lock.unlock() }
        other = nil
        update { $0.otherHub = nil }
    }

    /// The user tapped to scan again: a QR code the Hub put off may go once more.
    public func rescan() {
        lock.lock()
        defer { lock.unlock() }
        putOff.removeAll()
    }

    public func reissue() {
        lock.lock()
        if waiting() {
            lock.unlock()
            return
        }
        update {
            $0.busy = true
            $0.notice = nil
        }
        lock.unlock()
        finish { [self] in
            do {
                switch try link.reissue() {
                case .done: return .reissued
                case .notPaired: return .failed
                case .refused: return .reissueRefused
                }
            } catch is HubTrouble {
                return .reissueNotReached
            }
        }
    }

    /// Sends secret unless it was sent before, in this process or an earlier one: the Hub revokes a Device paired with
    /// a secret used twice (D23). A QR code read again after it was sent here is passed over quietly.
    private func start(_ url: URL, _ secret: String, _ expectedHubID: String?, quiet: Bool) {
        lock.lock()
        if waiting() {
            lock.unlock()
            return
        }
        if retryAt > now() {
            lock.unlock()
            return note(.tryLater)
        }
        if quiet && (sentHere.contains(secret) || putOff.contains(secret)) {
            lock.unlock()
            return
        }
        let fresh: Bool
        do {
            fresh = try sent.add(secret)
        } catch {
            lock.unlock()
            return note(.failed)
        }
        if !fresh {
            lock.unlock()
            return note(.secretSent)
        }
        sentHere.insert(secret)
        putOff.remove(secret)
        update {
            $0.busy = true
            $0.notice = nil
        }
        lock.unlock()
        finish { [self] in
            do {
                switch try link.pair(hubURL: url, secret: secret, expectedHubID: expectedHubID, deviceName: deviceName) {
                case .linked:
                    return .paired
                case .otherHub(let paired):
                    lock.lock()
                    other = paired
                    update { $0.otherHub = paired.unsent }
                    lock.unlock()
                    return nil
                }
            } catch let refused as Pairing.Refused {
                guard let seconds = refused.retryAfterSeconds, refused.status == Self.unauthorized,
                    refused.error?.code == .unauthorized
                else {
                    return .refused
                }
                // The Hub put the attempt off before it judged the secret, which is still good.
                lock.lock()
                sentHere.remove(secret)
                putOff.insert(secret)
                retryAt = now().saturating(plus: max(0, seconds).saturating(times: 1000))
                // A secret still kept as sent on disk needs a new code after a restart, and nothing is revoked.
                try? sent.remove(secret)
                lock.unlock()
                return .tryLater
            } catch let notKept as DeviceLink.NotKept {
                return self.notKept(notKept)
            } catch HubTrouble.otherHub {
                return .otherHubAnswered
            } catch HubTrouble.notReached {
                return .notReached
            }
        }
    }

    /// Runs work and shows what it ends with; anything it did not expect fails the step, not the app.
    private func finish(_ work: @escaping @Sendable () throws -> Notice?) {
        run { [self] in
            let notice: Notice?
            do {
                notice = try work()
            } catch {
                notice = .failed
            }
            let linked = link.linked()
            lock.lock()
            update {
                $0.linked = linked
                $0.busy = false
                $0.notice = notice
                $0.retryInMinutes = minutes(for: notice)
                $0.orphanDevice = notice == .pairedNotKept ? $0.orphanDevice : nil
            }
            lock.unlock()
        }
    }

    /// The Hub paired a Device whose link this device could not keep: the user revokes it on the Hub (decision Q2).
    private func notKept(_ failure: DeviceLink.NotKept) -> Notice {
        update { $0.orphanDevice = String(failure.deviceID.prefix(Self.orphanShown)) }
        return .pairedNotKept
    }

    private func waiting() -> Bool {
        let state = self.state
        return state.busy || state.otherHub != nil
    }

    private func note(_ notice: Notice) {
        update {
            $0.notice = notice
            $0.retryInMinutes = minutes(for: notice)
            $0.orphanDevice = nil
        }
    }

    private func update(_ change: (inout State) -> Void) {
        lock.lock()
        change(&current)
        let state = current
        lock.unlock()
        changed?(state)
    }

    /// The whole minutes, rounded up, until the Hub takes a pairing again; only tryLater has them.
    private func minutes(for notice: Notice?) -> Int64? {
        notice == .tryLater ? max(1, retryAt.saturating(minus: now()).saturating(plus: Self.minute - 1) / Self.minute) : nil
    }

    private static let minute: Int64 = 60_000
    private static let unauthorized = 401
    /// The first characters of a Device id, enough to find it among the Hub's devices (decision Q2).
    private static let orphanShown = 8
}

/// The Hub's Retry-After can be any number, so the times made from it stop at the ends of the range: a wait too long to
/// count stays a wait too long to see out.
extension Int64 {
    fileprivate func saturating(plus other: Int64) -> Int64 {
        let (sum, overflow) = addingReportingOverflow(other)
        return overflow ? (other > 0 ? .max : .min) : sum
    }

    fileprivate func saturating(minus other: Int64) -> Int64 {
        let (difference, overflow) = subtractingReportingOverflow(other)
        return overflow ? (other < 0 ? .max : .min) : difference
    }

    fileprivate func saturating(times other: Int64) -> Int64 {
        let (product, overflow) = multipliedReportingOverflow(by: other)
        return overflow ? ((self < 0) == (other < 0) ? .max : .min) : product
    }
}
