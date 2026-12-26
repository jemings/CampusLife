import Foundation
import Wire

/// The Hub's clock beside this iPad's, from the Date its answers carry (Android's sync/HubClock.kt). The Hub refuses a recall
/// made more than farthestAhead past its own clock (D41), and a refused one is lost, so the user is told before it is made.
/// What was heard goes on by elapsedMs, which no setting of the clock moves, and is kept only while the process lives: until
/// an answer comes nothing is known.
public final class HubClock: @unchecked Sendable {
    struct Heard: Sendable, Hashable {
        let at: Instant
        let elapsedMs: Int64
    }

    /// HARNESS, "Hub가 recall을 받는 규칙": exactly this far is taken.
    static let farthestAheadMs: Int64 = 24 * 3_600_000

    /// Called after each answer heard, on the thread that heard it.
    public var changed: (@Sendable () -> Void)?

    private let now: @Sendable () -> Instant
    private let elapsedMs: @Sendable () -> Int64
    private let lock = NSLock()
    private var last: Heard?

    /// elapsedMs counts on while the device sleeps.
    init(now: @escaping @Sendable () -> Instant, elapsedMs: @escaping @Sendable () -> Int64) {
        self.now = now
        self.elapsedMs = elapsedMs
    }

    public convenience init(now: @escaping @Sendable () -> Instant) {
        let clock = ContinuousClock()
        let start = clock.now
        self.init(now: now, elapsedMs: { start.duration(to: clock.now).components.seconds * 1000 })
    }

    var heard: Heard? {
        lock.lock()
        defer { lock.unlock() }
        return last
    }

    /// An answer of the paired Hub came just now, sent at at by its clock.
    public func hear(_ at: Instant) {
        let heard = Heard(at: at, elapsedMs: elapsedMs())
        lock.lock()
        last = heard
        lock.unlock()
        changed?()
    }

    /// Whether the Hub would refuse a recall made now, had it come by now.
    public var isDeviceAhead: Bool {
        guard let heard else { return false }
        return now().millisecondsSinceEpoch > heard.at.millisecondsSinceEpoch + elapsedMs() - heard.elapsedMs + Self.farthestAheadMs
    }

    /// The instant a Date header tells; nil for one that does not read.
    static func instant(ofDate header: String) -> Instant? {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        guard let date = formatter.date(from: header) else { return nil }
        return try? Instant(millisecondsSinceEpoch: Int64(date.timeIntervalSince1970) * 1000)
    }
}
