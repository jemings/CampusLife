import Foundation
import Wire

/// The Items "할 일" makes (#117 decision 7, D39), as values, as Android's agenda/ItemCreate.kt: a task or an event, one, or
/// one for each day of a weekly repeat as the Hub's repeat form makes them. items(_:) is the one check before the Outbox:
/// what it lets through is what the Hub takes, so no create waits there to be refused. Dates and times come from a date
/// input, not from typed text (#176 decision 5), so none is missing or unreadable.
public enum ItemCreate {
    /// The kinds made here: an assignment or an exam takes a course, which this form does not choose.
    public enum Kind: String, Sendable, Hashable, Codable, CaseIterable {
        case task
        case event

        public var item: ItemKind { self == .task ? .task : .event }
    }

    /// The most Items one repeat makes: the Hub's REPEAT_LIMIT, one batch of Mutations (batch_request maxItems).
    public static let repeatLimit = 200

    public enum Refusal: String, Error, Sendable, Hashable, Codable, CaseIterable {
        case noTitle
        case endsBeforeStart
        /// A moment or a date outside the years 0001 to 9999 the contract writes.
        case outOfYears
        case reminderTwice
        case noWeekday
        case untilBeforeFrom
        case tooMany
        /// No day of the repeat falls between its dates.
        case noDay
    }

    /// The form as filled in, on Seoul's clock: one Item from start on, or a repeat from weekdays on when it repeats. What the
    /// kind or the repeat hides is kept for when it is chosen back, and neither goes out nor stops the save.
    public struct Draft: Sendable, Hashable, Codable {
        public var kind = Kind.task
        public var title = ""
        public var repeats = false

        /// A task's; an event always has a date. One without a date shows under "날짜 없음".
        public var isDated = false
        /// Or it takes whole days.
        public var isTimed = true
        /// A task's due time or an event's start; the end moves with it.
        public var start: DisplayedMinute
        /// An event's; its end is a moment of its own, so it may fall on a later day.
        public var hasEnd = false
        public var end: DisplayedMinute
        public var reminders: [DisplayedMinute] = []

        /// ISO: Monday is 1 and Sunday is 7.
        public var weekdays: Set<Int> = []
        /// Each day's start; its end moves with it, within the day.
        public var opens = WallTime(minutesSinceMidnight: 9 * 60)
        public var closes = WallTime(minutesSinceMidnight: 10 * 60)
        /// The last day is not before it.
        public var from: CalendarDate
        /// The last day, which counts.
        public var until: CalendarDate

        /// A blank form at now: its times are at the next hour, its end an hour later, its repeat of today.
        init?(at now: Instant) {
            guard let today = ItemEdits.minute(.at(now)), let start = ItemEdits.nextHour(after: now) else { return nil }
            self.start = start
            end = start.adding(minutes: 60)
            from = today.date
            until = today.date
        }

        /// One more reminder: at the start if that shows and is still to come, or else at the next hour; an hour on from one
        /// there already.
        mutating func addReminder(at now: Instant) {}
    }

    /// The Items draft makes, or why it makes none.
    public static func items(_ draft: Draft) -> Result<[ItemData], Refusal> { .success([]) }

    /// How many days a rule has, counted as the Hub counts them: a long one is not walked.
    static func days(of rule: LocalTimeRule) -> Int { 0 }

    /// How many Items the repeat of draft makes; nil while its days and times make none.
    static func count(_ draft: Draft) -> Int? { nil }
}

/// A new Item from its form opened in a window until its Items are stored or it is thrown away (#205, #176 PR3). Where it is,
/// and what comes of it:
///
/// | saving | its form is open | its form was left |
/// |---|---|---|
/// | not yet | takes typing; closing it asks, if something is typed | gone, as the user threw it away |
/// | storing | takes no typing and no second save; closing it leaves it | goes on; stored, its Items show in the list |
/// | failed | says so, as it was typed, and takes the next save | is lost: every window's list says so until one opens it again or throws it away |
///
/// Stored, it is gone from each place. One the system closed with its window comes back with that, as one storing until the
/// Outbox tells whether it was stored.
public struct NewItem: Sendable, Hashable, Codable, Identifiable {
    /// The Mutation that makes its first Item: however often it is saved, it makes its Items once.
    public internal(set) var id: String
    public internal(set) var draft: ItemCreate.Draft
    public internal(set) var saving = AgendaWindow.Saving.notYet
    /// Why the last save made nothing, until the next edit.
    public internal(set) var refusal: ItemCreate.Refusal?
    /// How many saves came to nothing while it was open: the same trouble again is told again.
    public internal(set) var misses = 0
    /// The form as it was opened.
    private let blank: ItemCreate.Draft

    init(_ draft: ItemCreate.Draft) {
        id = newID()
        self.draft = draft
        blank = draft
    }

    /// One kept as text; nil when this build cannot read it.
    public init?(text: String) { nil }

    /// It as text, for its window to keep.
    public var text: String? { nil }

    /// It as its save failed.
    var notStored: NewItem {
        var new = self
        new.saving = .failed
        return new
    }

    /// Closing it would lose something typed.
    public var isTyped: Bool { false }

    /// How many Items its repeat makes; nil while its days and times make none.
    public var count: Int? { ItemCreate.count(draft) }
}

extension DisplayedMinute {
    /// Minutes on the display zone's clock from 1970-01-01T00:00 there.
    var minutes: Int { date.daysSinceEpoch * 1440 + time.minutesSinceMidnight }

    func adding(minutes: Int) -> DisplayedMinute {
        let sum = self.minutes + minutes
        let time = WallTime(minutesSinceMidnight: sum)
        return DisplayedMinute(date: CalendarDate(daysSinceEpoch: (sum - time.minutesSinceMidnight) / 1440), time: time)
    }
}
