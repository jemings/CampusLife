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

/// Keeps the center's pending notifications to the plan of the Items shown (#16 decision 11).
public actor AlarmScheduler {
    private let center: any NotificationCenterPort
    private let items: @Sendable () throws -> [UserData.ItemView]
    private let settings: AlarmSettings
    private let now: @Sendable () -> Instant
    private let zone: @Sendable () -> TimeZone

    public init(
        center: any NotificationCenterPort, items: @escaping @Sendable () throws -> [UserData.ItemView], settings: AlarmSettings,
        now: @escaping @Sendable () -> Instant, zone: @escaping @Sendable () -> TimeZone
    ) {
        self.center = center
        self.items = items
        self.settings = settings
        self.now = now
        self.zone = zone
    }

    @discardableResult
    public func replan() async throws -> [Alarm] {
        []
    }

    /// Plans again after the replans asked for before; a write and a pass ask this way.
    public nonisolated func replanSoon() {}

    /// How many replans were asked for with replanSoon.
    public nonisolated var requests: Int { 0 }

    /// Returns once every replan asked for so far has run.
    public nonisolated func idle() async {}
}
