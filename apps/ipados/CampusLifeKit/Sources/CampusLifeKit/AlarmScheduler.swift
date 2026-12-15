import Foundation
import Wire

/// A notification as the center keeps it: id is the alarm's key.
public struct LocalNotification: Sendable, Hashable {
    public let id: String
    public let title: String
    public let body: String?
    /// When it fires, as calendar fields in a zone.
    public let fire: DateComponents

    public init(id: String, title: String, body: String?, fire: DateComponents) {
        self.id = id
        self.title = title
        self.body = body
        self.fire = fire
    }
}

/// The device's notification center: what is pending, adding one, taking some away.
public protocol NotificationCenterPort: Sendable {
    func pendingIDs() async -> Set<String>
    func add(_ notification: LocalNotification) async throws
    func remove(_ ids: Set<String>) async
}

/// Keeps the center's pending notifications to the plan of the Items shown (#16 decision 11): a replan takes away what
/// is pending and not in the plan, then adds the plan, an alarm's key as its id, so the center replaces one it holds.
/// The same replan twice takes nothing away. Each fires at its instant, named in the device's zone at that replan.
public actor AlarmScheduler {
    private let center: any NotificationCenterPort
    private let items: @Sendable () async throws -> [UserData.ItemView]
    private let settings: AlarmSettings
    private let now: @Sendable () -> Instant
    private let zone: @Sendable () -> TimeZone
    private let chain = Chain()

    public init(
        center: any NotificationCenterPort, items: @escaping @Sendable () async throws -> [UserData.ItemView], settings: AlarmSettings,
        now: @escaping @Sendable () -> Instant, zone: @escaping @Sendable () -> TimeZone
    ) {
        self.center = center
        self.items = items
        self.settings = settings
        self.now = now
        self.zone = zone
    }

    /// Plans from the Items shown now and leaves the center holding that plan.
    @discardableResult
    public func replan() async throws -> [Alarm] {
        let plan = AlarmPlanner.plan(items: try await items(), classAlarms: settings.classAlarms(), now: now())
        let stale = await center.pendingIDs().subtracting(plan.map(\.key))
        if !stale.isEmpty { await center.remove(stale) }
        let zone = zone()
        for alarm in plan {
            try await center.add(Self.notification(alarm, in: zone))
        }
        return plan
    }

    /// Plans again after the replans asked for before; a write and a pass ask this way.
    public nonisolated func replanSoon() {
        chain.append { _ = try? await self.replan() }
    }

    /// How many replans were asked for with replanSoon.
    public nonisolated var requests: Int { chain.count }

    /// Returns once every replan asked for so far has run.
    public nonisolated func idle() async {
        await chain.last?.value
    }

    /// A class says "<title> 수업" and its start in the display zone with its room; a reminder says its Item's title.
    static func notification(_ alarm: Alarm, in zone: TimeZone) -> LocalNotification {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let date = Date(timeIntervalSince1970: TimeInterval(alarm.at.millisecondsSinceEpoch) / 1000)
        var fire = calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
        fire.calendar = calendar
        fire.timeZone = zone
        switch alarm.kind {
        case .classStart:
            let start = alarm.startsAt.map(Self.clock)
            let body = [start, alarm.detail].compactMap { $0 }.joined(separator: " · ")
            return LocalNotification(id: alarm.key, title: "\(alarm.title) 수업", body: body.isEmpty ? nil : body, fire: fire)
        case .reminder:
            return LocalNotification(id: alarm.key, title: alarm.title, body: nil, fire: fire)
        }
    }

    /// "09:00": an instant's wall time in the display zone (D11).
    private static func clock(_ instant: Instant) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: displayZone) ?? .current
        let parts = calendar.dateComponents(
            [.hour, .minute], from: Date(timeIntervalSince1970: TimeInterval(instant.millisecondsSinceEpoch) / 1000)
        )
        return String(format: "%02d:%02d", parts.hour ?? 0, parts.minute ?? 0)
    }
}

/// Replans asked for one after another, each after the one before.
private final class Chain: @unchecked Sendable {
    private let lock = NSLock()
    private var tail: Task<Void, Never>?
    private var asked = 0

    func append(_ work: @escaping @Sendable () async -> Void) {
        lock.lock()
        defer { lock.unlock() }
        let previous = tail
        asked += 1
        tail = Task {
            await previous?.value
            await work()
        }
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return asked
    }

    var last: Task<Void, Never>? {
        lock.lock()
        defer { lock.unlock() }
        return tail
    }
}
