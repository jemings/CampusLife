import Foundation
import Wire

/// The pre-class alarm, a setting of this device only and no contract field (#16 decision 11).
public struct ClassAlarms: Sendable, Hashable {
    public static let defaultLeadMinutes = 10
    public static let maxLeadMinutes = 120

    public let enabled: Bool
    public let leadMinutes: Int

    public init(enabled: Bool = true, leadMinutes: Int = ClassAlarms.defaultLeadMinutes) throws {
        self.enabled = enabled
        self.leadMinutes = leadMinutes
    }
}

public enum AlarmKind: Sendable, Hashable {
    case classStart
    case reminder
}

/// One local notification at at; key names it across plans, so a plan replaces the one before it.
public struct Alarm: Sendable, Hashable {
    public let key: String
    public let at: Instant
    public let kind: AlarmKind
    public let itemID: String
    public let title: String
    /// A class's start; nil for a reminder.
    public let startsAt: Instant?
    /// A class's room.
    public let detail: String?
}

/// Which alarms the Items shown ask for (#16 decision 11, D19).
public enum AlarmPlanner {
    public static let horizonDays: Int64 = 30
    public static let maxAlarms = 64

    public static func plan(items: [UserData.ItemView], classAlarms: ClassAlarms, now: Instant) -> [Alarm] {
        []
    }
}
