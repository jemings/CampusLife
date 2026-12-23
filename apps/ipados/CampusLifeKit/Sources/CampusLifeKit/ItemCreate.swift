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
        /// Its Items were made before, from something else: a form changes none of what it made (D39).
        case made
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
        public var start: DisplayedMinute { didSet { end = end.adding(minutes: start.minutes - oldValue.minutes) } }
        /// An event's; its end is a moment of its own, so it may fall on a later day.
        public var hasEnd = false
        public var end: DisplayedMinute
        public var reminders: [DisplayedMinute] = []

        /// ISO: Monday is 1 and Sunday is 7.
        public var weekdays: Set<Int> = []
        /// Each day's start; its end moves with it.
        public var opens = WallTime(minutesSinceMidnight: 9 * 60) {
            didSet {
                guard closing > oldValue.minutesSinceMidnight else { return }
                closing += opens.minutesSinceMidnight - oldValue.minutesSinceMidnight
            }
        }
        /// Within the day: its last minute while the start has moved the end past midnight.
        public var closes: WallTime {
            get { WallTime(minutesSinceMidnight: min(closing, 1439)) }
            set { closing = newValue.minutesSinceMidnight }
        }
        /// The end in minutes from the day's midnight, over the next one too, so it is where it was as the start comes back.
        private var closing = 10 * 60
        /// The last day is not before it.
        public var from: CalendarDate { didSet { until = max(until, from) } }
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
        mutating func addReminder(at now: Instant) {
            let shows = isTimed && (kind == .event || isDated)
            guard var next = if shows, let at = start.instant, at > now { start } else { ItemEdits.nextHour(after: now) } else { return }
            while reminders.contains(next) { next = next.adding(minutes: 60) }
            reminders.append(next)
        }
    }

    /// The Items draft makes, or why it makes none.
    public static func items(_ draft: Draft) -> Result<[ItemData], Refusal> {
        let title = draft.title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { return .failure(.noTitle) }
        do {
            return .success(try draft.repeats ? weekly(draft, title) : [once(draft, title)])
        } catch {
            return .failure(error)
        }
    }

    private static func once(_ draft: Draft, _ title: String) throws(Refusal) -> ItemData {
        var reminders: [Instant] = []
        for each in draft.reminders {
            guard let at = each.instant else { throw .outOfYears }
            reminders.append(at)
        }
        guard case .success = ItemEdits.checked(reminders) else { throw .reminderTwice }
        var item = ItemData(kind: draft.kind.item, title: title, fields: fields(draft.kind, reminders))
        guard draft.kind == .event || draft.isDated else { return item }
        if !draft.isTimed { item.allDay = true }
        let start = try value(draft.start, isTimed: draft.isTimed)
        if draft.kind == .task {
            item.dueAt = start
            return item
        }
        item.startsAt = start
        guard draft.hasEnd else { return item }
        let end = try value(draft.end, isTimed: draft.isTimed)
        // An end at the start is taken, and of whole days the last one counts (item.json x-range-order, not strict).
        switch (start, end) {
        case (.at(let start), .at(let end)) where end < start: throw .endsBeforeStart
        case (.on(let first), .on(let last)) where last.date < first.date: throw .endsBeforeStart
        default: item.endsAt = end
        }
        return item
    }

    private static func value(_ minute: DisplayedMinute, isTimed: Bool) throws(Refusal) -> DateValue {
        guard isTimed else { return .on(LocalDay(date: try inYears(minute.date), tz: displayZone)) }
        guard let at = minute.instant else { throw .outOfYears }
        return .at(at)
    }

    /// One Item for each day of the repeat.
    private static func weekly(_ draft: Draft, _ title: String) throws(Refusal) -> [ItemData] {
        let rule = try rule(draft)
        guard let days = try? rule.occurrences(), !days.isEmpty else { throw .noDay }
        return days.map { ItemData(kind: draft.kind.item, title: title, startsAt: .at($0.start), endsAt: .at($0.end), fields: fields(draft.kind, [])) }
    }

    private static func rule(_ draft: Draft) throws(Refusal) -> LocalTimeRule {
        guard !draft.weekdays.isEmpty else { throw .noWeekday }
        guard draft.opens < draft.closes else { throw .endsBeforeStart }
        let from = try inYears(draft.from), until = try inYears(draft.until)
        guard from <= until else { throw .untilBeforeFrom }
        let rule = LocalTimeRule(weekdays: Array(draft.weekdays), start: draft.opens, end: draft.closes, tz: displayZone, fromDate: from, untilDate: until)
        guard days(of: rule) <= repeatLimit else { throw .tooMany }
        return rule
    }

    /// How many days a rule has, counted as the Hub counts them: a long one is not walked.
    static func days(of rule: LocalTimeRule) -> Int {
        let length = rule.untilDate.daysSinceEpoch - rule.fromDate.daysSinceEpoch + 1
        let rest = (0..<length % 7).filter { rule.weekdays.contains(CalendarDate(daysSinceEpoch: rule.fromDate.daysSinceEpoch + $0).isoWeekday) }
        return length / 7 * rule.weekdays.count + rest.count
    }

    /// How many Items the repeat of draft makes; nil while its days and times make none.
    static func count(_ draft: Draft) -> Int? {
        (try? rule(draft)).map(days).flatMap { $0 > 0 ? $0 : nil }
    }

    /// A new task's progress is planned (decision 7); an event has none.
    private static func fields(_ kind: Kind, _ reminders: [Instant]) -> [String: JSONValue] {
        var fields: [String: JSONValue] = kind == .task ? ["progress": .string(ItemProgress.planned.rawValue)] : [:]
        if !reminders.isEmpty { fields["reminders"] = ItemEdits.json(reminders) }
        return fields
    }

    private static func inYears(_ date: CalendarDate) throws(Refusal) -> CalendarDate {
        guard let date = try? CalendarDate(parsing: date.text) else { throw .outOfYears }
        return date
    }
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
/// Stored, it is gone from each place. One the system closed with its window comes back with that as it was, and goes again
/// once the store tells that its Items were made; one that was storing takes no typing until then, and failed if they were not.
/// One changed since it made them stays as it was typed and says so: it makes nothing more.
public struct NewItem: Sendable, Hashable, Codable, Identifiable {
    /// This form in its window; one that is lost and opened again is another.
    public internal(set) var id = newID()
    /// What its Items have their ids from (D4): saved however often, in whichever window, it makes them once.
    let seed: String
    public internal(set) var draft: ItemCreate.Draft
    public internal(set) var saving = AgendaWindow.Saving.notYet
    /// Why the last save made nothing, until the next edit.
    public internal(set) var refusal: ItemCreate.Refusal?
    /// How many saves came to nothing while it was open: the same trouble again is told again.
    public internal(set) var misses = 0
    /// The form as it was opened.
    private let blank: ItemCreate.Draft

    init(_ draft: ItemCreate.Draft) {
        seed = newID()
        self.draft = draft
        blank = draft
    }

    /// One kept as text; nil when this build cannot read it.
    public init?(text: String) {
        guard let kept = try? WireJSON.decode(NewItem.self, from: Data(text.utf8)) else { return nil }
        self = kept
    }

    /// It as text, for its window to keep.
    public var text: String? { try? jsonText(self) }

    /// It as its save ended, which stored nothing.
    func notStored(_ written: AgendaModel.Written) -> NewItem {
        var new = self
        new.saving = written == .made ? .notYet : .failed
        new.refusal = written == .made ? .made : nil
        return new
    }

    /// Closing it would lose something typed.
    public var isTyped: Bool { draft != blank }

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
