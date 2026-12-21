import Foundation

/// Local dates from first to last, both included.
public struct DateRange: Sendable, Hashable {
    public let first: CalendarDate
    public let last: CalendarDate

    public init(first: CalendarDate, last: CalendarDate) throws {
        guard first <= last else {
            throw WireFormatError("a date range from \(first) cannot end on \(last)")
        }
        self.first = first
        self.last = last
    }

    /// Whether the two share a day.
    public func meets(_ other: DateRange) -> Bool {
        first <= other.last && other.first <= last
    }
}

/// The agenda (#10 decision 11, #117 decision 2): on which local dates of the display zone each date of an Item falls,
/// as the Hub's agenda.entries places them. An instant falls on its day there, so 15:00:00.000Z is the next day; a
/// local_date on its own date whatever its zone; a time that ends at 00:00 there after it starts ends on the day before.
/// A course's classes are not entries here: its timetable expands with LocalTimeRule.occurrences. The contract's agenda
/// vectors hold the rule.
public enum Agenda {
    /// What an entry's date is to its Item.
    public enum Role: String, Sendable, Hashable {
        /// It is due: due_at.
        case due
        /// It takes place: starts_at, to ends_at when it has one.
        case happens
        /// Applications open: an opportunity's starts_at.
        case opens
        /// A lecture_session's date.
        case session
    }

    /// One date of an Item on the agenda, and the local dates it falls on.
    public struct Entry: Sendable, Hashable {
        public let item: Item
        public let role: Role
        public let start: DateValue
        public let end: DateValue?
        public let allDay: Bool
        public let days: DateRange

        init(item: Item, role: Role, start: DateValue, end: DateValue?, allDay: Bool, zone: TimeZone) throws {
            self.item = item
            self.role = role
            self.start = start
            self.end = end
            self.allDay = allDay
            let first = start.day(in: zone)
            days = try DateRange(first: first, last: end.map { Agenda.lastDay(from: start, to: $0, in: zone) } ?? first)
        }
    }

    /// The progress of a done Item, which the Hub's planner leaves out of what is coming (D35).
    public static let done: Set<ItemProgress> = [.completed, .cancelled]

    /// Whether an Item's fields say it is done (#117 decision 1): its reminders ring on no device, and are kept. A
    /// progress this build does not know is not done.
    public static func isDone(_ fields: [String: JSONValue]) -> Bool {
        guard case .string(let text)? = fields["progress"], let progress = ItemProgress(rawValue: text) else { return false }
        return done.contains(progress)
    }

    /// The role of a starts_at that does not take place, by kind; any other kind's starts_at happens.
    private static let starts: [ItemKind: Role] = [.opportunity: .opens]

    /// Every entry of an Item out of the trash that falls on a day of window: by its first day, all-day ones first, then
    /// by start.
    public static func entries(_ items: [Item], window: DateRange) throws -> [Entry] {
        let zone = try TimeZone.display()
        return try items.filter { $0.deletedAt == nil }
            .flatMap { try own($0, zone: zone) }
            .filter { window.meets($0.days) }
            .sorted { order($0) < order($1) }
    }

    private static func own(_ item: Item, zone: TimeZone) throws -> [Entry] {
        let allDay = item.allDay == true
        var found: [Entry] = []
        if let start = item.startsAt {
            found.append(try Entry(item: item, role: starts[item.kind] ?? .happens, start: start, end: item.endsAt, allDay: allDay, zone: zone))
        }
        if let due = item.dueAt {
            found.append(try Entry(item: item, role: .due, start: due, end: nil, allDay: allDay, zone: zone))
        }
        if item.kind == .lectureSession, case .lectureSession(let fields) = try item.typedFields() {
            found.append(try Entry(item: item, role: .session, start: .on(fields.date), end: nil, allDay: true, zone: zone))
        }
        return found
    }

    /// The day end falls on, or the day before when it is a time after start at 00:00 in the display zone.
    private static func lastDay(from start: DateValue, to end: DateValue, in zone: TimeZone) -> CalendarDate {
        let last = end.day(in: zone)
        guard case .at(let opens) = start, case .at(let closes) = end, closes > opens else { return last }
        return closes.wallMilliseconds(in: zone) % millisecondsPerDay == 0 ? CalendarDate(daysSinceEpoch: last.daysSinceEpoch - 1) : last
    }

    private static func order(_ entry: Entry) -> OrderKey {
        OrderKey(first: entry.days.first, timed: !entry.allDay, start: entry.start.text, role: entry.role.rawValue, id: entry.item.id)
    }

    private struct OrderKey: Comparable {
        let first: CalendarDate
        let timed: Bool
        let start: String
        let role: String
        let id: String

        static func < (lhs: OrderKey, rhs: OrderKey) -> Bool {
            if lhs.first != rhs.first { return lhs.first < rhs.first }
            if lhs.timed != rhs.timed { return !lhs.timed }
            return (lhs.start, lhs.role, lhs.id) < (rhs.start, rhs.role, rhs.id)
        }
    }
}

/// An Item's reminders beside its due time, as the Hub's Item form reads them (#10 decision 1, D35); the contract's
/// reminder vectors hold the rule. Both keep the reminders in their own order: a patch's `from` is the array as cached.
public enum Reminders {
    /// The reminders after dueAt: after the instant, or for an all-day due date from 00:00 of the next day in the display
    /// zone.
    public static func late(dueAt: DateValue?, reminders: [Instant]) throws -> [Instant] {
        switch dueAt {
        case nil:
            return []
        case .at(let due)?:
            return reminders.filter { $0 > due }
        case .on(let day)?:
            let midnight = Int64(day.date.daysSinceEpoch + 1) * millisecondsPerDay
            guard let bound = try TimeZone.display().instant(atWallMilliseconds: midnight) else { return [] }
            return reminders.filter { $0 >= bound }
        }
    }

    /// The reminders moved by as much as the due time moves: an instant by its length, an all-day date by its days on the
    /// display zone's wall clock, where two the wall clock makes one are kept once where the first was. None when there
    /// are none to move, when a move from one shape to the other has no length, or when a reminder would leave the years
    /// an instant holds.
    public static func moved(_ reminders: [Instant], from: DateValue, to: DateValue) throws -> [Instant]? {
        guard !reminders.isEmpty else { return nil }
        switch (from, to) {
        case (.at(let before), .at(let after)):
            let length = after.millisecondsSinceEpoch - before.millisecondsSinceEpoch
            return try? reminders.map { try Instant(millisecondsSinceEpoch: $0.millisecondsSinceEpoch + length) }
        case (.on(let before), .on(let after)):
            let zone = try TimeZone.display()
            let length = Int64(after.date.daysSinceEpoch - before.date.daysSinceEpoch) * millisecondsPerDay
            let moved = reminders.map { zone.instant(atWallMilliseconds: $0.wallMilliseconds(in: zone) + length) }
            guard !moved.contains(nil) else { return nil }
            var kept = Set<Instant>()
            return moved.compactMap { $0 }.filter { kept.insert($0).inserted }
        default:
            return nil
        }
    }
}

extension TimeZone {
    static func display() throws -> TimeZone {
        guard let zone = TimeZone(identifier: displayZone) else {
            throw WireFormatError("\(displayZone) is not a time zone this system knows")
        }
        return zone
    }

    /// The instant at which this zone's wall clock shows `wall`, counted in milliseconds from 1970-01-01T00:00 on that
    /// clock; nil outside the years 0001 to 9999. A skipped wall time is read with the offset before the gap and a
    /// repeated one as its first occurrence (HARNESS).
    func instant(atWallMilliseconds wall: Int64) -> Instant? {
        let offsets = Set([wall - millisecondsPerDay, wall, wall + millisecondsPerDay].map(offsetMilliseconds(at:)))
        let readings = offsets.map { wall - $0 }.filter { wall - $0 == offsetMilliseconds(at: $0) }
        let milliseconds: Int64
        if let earliest = readings.min() {
            milliseconds = earliest
        } else {
            // In a gap, the reading with the largest offset falls before the transition, where the offset before it holds.
            milliseconds = wall - offsetMilliseconds(at: wall - offsets.max()!)
        }
        return try? Instant(millisecondsSinceEpoch: milliseconds)
    }

    func offsetMilliseconds(at milliseconds: Int64) -> Int64 {
        Int64(secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(milliseconds) / 1000))) * 1000
    }
}

extension Instant {
    /// The instant as the zone's wall clock shows it, in milliseconds from 1970-01-01T00:00 on that clock.
    func wallMilliseconds(in zone: TimeZone) -> Int64 {
        millisecondsSinceEpoch + zone.offsetMilliseconds(at: millisecondsSinceEpoch)
    }
}

extension DateValue {
    /// The local date it falls on: an instant's day in zone, a local_date's own date whatever its zone.
    func day(in zone: TimeZone) -> CalendarDate {
        switch self {
        case .at(let instant):
            let wall = instant.wallMilliseconds(in: zone)
            return CalendarDate(daysSinceEpoch: Int(wall >= 0 ? wall / millisecondsPerDay : (wall + 1) / millisecondsPerDay - 1))
        case .on(let day):
            return day.date
        }
    }

    /// The value as the contract writes it, an instant's text or a local_date's date.
    var text: String {
        switch self {
        case .at(let instant): instant.text
        case .on(let day): day.date.text
        }
    }
}
