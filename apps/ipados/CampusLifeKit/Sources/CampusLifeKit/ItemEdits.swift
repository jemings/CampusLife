import Foundation
import Wire

/// The edits the Item screen makes (#117 decisions 6 and 9, D39), as values, as Android's agenda/ItemEdits.kt. A reminders
/// array is checked here once before the Outbox, so no Mutation the Hub would refuse is queued: each moment once
/// (uniqueItems), each an instant the contract writes. Where the reminders go with the due time, and which ring after it,
/// is Wire's (Reminders), as the Hub's Item form reads it. A day and a time come from a date input, not from typed text
/// (#176 decision 5), so nothing here reads any.
public enum ItemEdits {
    static let progress = "fields.progress"
    static let reminders = "fields.reminders"
    static let due = "due_at"

    /// The kinds with a due time and reminders (DOMAIN-MODEL).
    public static let dated: Set<ItemKind> = [.task, .assignment, .exam, .event, .opportunity, .announcement]

    /// Why an edit is not queued.
    public enum Refusal: Error, Sendable, Hashable {
        /// The reminder is one the Item has (each moment once).
        case alreadyThere
        /// An instant outside the years 0001 to 9999 the contract writes.
        case outOfYears
        /// The due time is being edited: the Item's dates change in one form at a time, as the Hub's Item form is one.
        case dueOpen
    }

    /// The dates of an Item as an edit starts from them: the JSON as this device has it, which goes out as seen (D18), and
    /// what it reads as.
    struct Drawn: Sendable, Hashable {
        let due: JSONValue
        let reminders: JSONValue
        let allDay: Bool

        var dueValue: DateValue? { dateValue(due) }
    }

    /// A due_at as it reads; nil for none.
    static func dateValue(_ value: JSONValue) -> DateValue? { try? value.decoded(as: DateValue.self) }

    /// What a move of the due time writes, and what it warns of.
    public struct DueMove: Sendable, Hashable {
        public let to: DateValue
        /// The reminders moved with the due time, in their own order; nil when they stay as they are.
        public let reminders: [Instant]?
        /// The reminders that ring after the due time once it is saved.
        public let late: [Instant]
        /// The move was asked for but has no length, or a reminder would leave the years: they stay.
        public let notMoved: Bool
        /// Two reminders the move put at the same moment were kept as one.
        public let merged: Bool
    }

    /// What saving a due time does.
    public enum DueChange: Sendable, Hashable {
        /// It is as it was drawn: nothing is written, as the Hub's Item form writes no key left as drawn.
        case unchanged
        case refused(Refusal)
        case saves(DueMove)
    }

    /// The progress values kind takes, nil for none: a task always has one, an assignment and an opportunity may not.
    public static func progressChoices(_ kind: ItemKind) -> [ItemProgress?] {
        switch kind {
        case .task: ItemProgress.allCases
        case .assignment, .opportunity: ItemProgress.allCases + [nil]
        default: []
        }
    }

    /// The reminders value holds, in their own order; nil when they do not all read.
    static func held(_ value: JSONValue) -> [Instant]? {
        value == .null ? [] : try? value.decoded(as: [Instant].self)
    }

    /// The reminders value holds that this build reads, in their own order.
    static func readable(_ value: JSONValue) -> [Instant] {
        guard case .array(let held) = value else { return [] }
        return held.compactMap { try? $0.decoded(as: Instant.self) }
    }

    /// held with at after them.
    static func added(_ held: [Instant], _ at: Instant) -> Result<[Instant], Refusal> {
        checked(held + [at])
    }

    /// held without at.
    static func removed(_ held: [Instant], _ at: Instant) -> Result<[Instant], Refusal> {
        checked(held.filter { $0 != at })
    }

    /// The one check before the Outbox: each moment once.
    static func checked(_ reminders: [Instant]) -> Result<[Instant], Refusal> {
        Set(reminders).count == reminders.count ? .success(reminders) : .failure(.alreadyThere)
    }

    /// The reminders as a patch writes them: the array, or none when there are none left.
    static func json(_ reminders: [Instant]) -> JSONValue {
        reminders.isEmpty ? .null : .array(reminders.map { .string($0.text) })
    }

    static func json(_ due: DateValue) -> JSONValue {
        switch due {
        case .at(let instant): .string(instant.text)
        case .on(let day): .object(["date": .string(day.date.text), "tz": .string(day.tz)])
        }
    }

    /// The minute due shows at on Seoul's clock; an all-day date at its midnight, the time being no part of it.
    static func minute(_ due: DateValue) -> DisplayedMinute? {
        switch due {
        case .at(let instant): try? DisplayedMinute(millisecondsSinceEpoch: instant.millisecondsSinceEpoch)
        case .on(let day): DisplayedMinute(date: day.date, time: .midnight)
        }
    }

    /// The hour that begins next on Seoul's clock, which an input with nothing to start from shows.
    static func nextHour(after now: Instant) -> DisplayedMinute? {
        let hour: Int64 = 3_600_000
        guard var next = try? DisplayedMinute(millisecondsSinceEpoch: now.millisecondsSinceEpoch + hour) else { return nil }
        next.time = WallTime(minutesSinceMidnight: next.time.minutesSinceMidnight / 60 * 60)
        return next
    }

    /// Saving the due time picked over drawn, in the shape the Item has: an all-day date in its own zone, or an instant.
    /// The minute drawn picked again is nothing to write, so a due time with seconds stays as it is; one outside the years
    /// the contract writes is refused; any other moves the due time, and with move its reminders by Wire's rule. Reminders
    /// this build cannot read stay, and the warning of the late ones reads those it can.
    static func dueChange(_ picked: DisplayedMinute, over drawn: Drawn, move: Bool) -> DueChange {
        let before = drawn.dueValue
        if let before, let shown = minute(before), shown.date == picked.date, drawn.allDay || shown.time == picked.time { return .unchanged }
        let to: DateValue
        if drawn.allDay {
            let zone = if case .on(let day)? = before { day.tz } else { displayZone }
            guard (try? CalendarDate(parsing: picked.date.text)) != nil else { return .refused(.outOfYears) }
            to = .on(LocalDay(date: picked.date, tz: zone))
        } else {
            guard let instant = picked.instant else { return .refused(.outOfYears) }
            to = .at(instant)
        }
        let held = held(drawn.reminders)
        return .saves(dueMove(held ?? readable(drawn.reminders), from: before, to: to, move: move && held != nil))
    }

    /// A move of the due time as the Hub's Item form makes it: when move asks and there are reminders held, they move with
    /// it; the reminders that then ring after to are warned of.
    static func dueMove(_ held: [Instant], from: DateValue?, to: DateValue, move: Bool) -> DueMove {
        let moving = move && from != nil && !held.isEmpty
        let moved = moving ? from.flatMap { try? Reminders.moved(held, from: $0, to: to) } : nil
        return DueMove(
            to: to, reminders: moved, late: (try? Reminders.late(dueAt: to, reminders: moved ?? held)) ?? [],
            notMoved: moving && moved == nil, merged: moved.map { $0.count < held.count } ?? false
        )
    }
}
