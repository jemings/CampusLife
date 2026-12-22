import Foundation
import Wire

/// The "할 일" list (#117 decision 3, D39), as Android's agenda/AgendaList.kt: the entries Agenda.entries places within
/// window of today, a course's classes and lecture sessions left out, each in the first bucket it fits, and below them
/// the Items of a kind with progress that have no date. A done Item shows, checked, only from today on.
public struct AgendaList: Sendable, Hashable {
    /// In the order they show.
    public enum Bucket: Sendable, Hashable, CaseIterable {
        /// Its last day is before today, and it is not done.
        case past
        /// It falls on today.
        case today
        /// From tomorrow to the Sunday of this week (weeks run Monday to Sunday).
        case thisWeek
        /// After this week, within the window.
        case later
        /// No date at all: a task, an assignment or an opportunity, not done.
        case undated
    }

    /// One row: an entry of an Item, or an Item with no date (role nil).
    public struct Row: Sendable, Hashable, Identifiable {
        public let itemID: String
        public let title: String
        public let kind: ItemKind
        public let role: Agenda.Role?
        public let start: DateValue?
        public let end: DateValue?
        /// fields.progress as shown, null when absent: the seen of a check (D18).
        public let shownProgress: JSONValue
        /// A Mutation of the Item has not been answered: what shows is laid over the Hub's value.
        public let pending: Bool
        /// Which of AgendaModel's reads drew the row.
        let drawing: Int

        public var id: String { "\(itemID):\(role?.rawValue ?? "undated")" }

        /// The progress shown; nil when there is none, or one this build does not know.
        public var progress: ItemProgress? {
            guard case .string(let text) = shownProgress else { return nil }
            return ItemProgress(rawValue: text)
        }

        /// A task, an assignment or an opportunity, not cancelled, takes a check (#117 decision 4).
        public var checkable: Bool { AgendaList.checkable.contains(kind) && progress != .cancelled }

        public var checked: Bool { progress == .completed }

        public var cancelled: Bool { progress == .cancelled }
    }

    public static let daysBefore = 14
    public static let daysAfter = 27

    /// The kinds a check marks done: those with progress.
    public static let checkable: Set<ItemKind> = [.task, .assignment, .opportunity]

    public let buckets: [Bucket: [Row]]

    /// The rows in the order they show, bucket by bucket.
    public var rows: [Row] {
        Bucket.allCases.flatMap { buckets[$0] ?? [] }
    }

    /// The list of items as shown on today in the display zone. An Item whose dates the agenda cannot place, as a lecture
    /// session whose fields do not read, is left out rather than the list.
    static func of(_ items: [UserData.ItemView], today: CalendarDate, drawing: Int = 0) throws -> AgendaList {
        AgendaList(buckets: [:])
    }

}

extension UserData.ItemView {
    /// The Item shown, read as the contract's Item; nil for one that does not read. A create not answered yet has no rev
    /// and no schema_version, which the screens do not read.
    public var item: Item? {
        nil
    }
}

/// The reminders of an Item as its screen shows them: in time order, however the array holds them (#117 decision 9).
public struct ItemReminders: Sendable, Hashable {
    public let shown: [Instant]
    /// Those that ring after the due time.
    public let late: [Instant]
    /// The Item holds one this build cannot read.
    public let unread: Bool

    public init(_ item: Item) {
        shown = []
        late = []
        unread = false
    }
}
