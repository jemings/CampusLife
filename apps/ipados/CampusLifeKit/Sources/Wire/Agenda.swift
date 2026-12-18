/// Local dates from first to last, both included.
public struct DateRange: Sendable, Hashable {
    public var first: CalendarDate
    public var last: CalendarDate

    public init(first: CalendarDate, last: CalendarDate) throws {
        self.first = first
        self.last = last
    }
}

/// The agenda, the Hub's agenda.entries over cached Items.
public enum Agenda {
    public enum Role: String, Sendable, Hashable {
        case due, happens, opens, session
    }

    public struct Entry: Sendable, Hashable {
        public var item: Item
        public var role: Role
        public var start: DateValue
        public var end: DateValue?
        public var allDay: Bool
        public var days: DateRange
    }

    public static let done: Set<ItemProgress> = []

    public static func entries(_ items: [Item], window: DateRange) throws -> [Entry] {
        []
    }
}

public enum Reminders {
    public static func late(dueAt: DateValue?, reminders: [Instant]) throws -> [Instant] {
        []
    }

    public static func moved(_ reminders: [Instant], from: DateValue, to: DateValue) throws -> [Instant]? {
        nil
    }
}
