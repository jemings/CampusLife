import Foundation
import Wire

/// The open ConflictRecords and their resolution (#16 PR8 decision 2), as the Hub's /conflicts page shows and resolves
/// them (conflicts_admin.py). A screen picks a choice per unit; the mutation_ids, each from and from_hash, whether a
/// restore goes first and the check before it are all made here. wrote runs after each resolve that queued something.
public final class Conflicts: @unchecked Sendable {
    /// Keys an Item holds only together (user_data.py BOUND_KEYS): a record shows and takes each group whole.
    public static let boundKeys: [Set<String>] = [["all_day", "starts_at", "due_at", "ends_at"]]

    /// Keys shown and taken together.
    public struct Unit: Sendable, Hashable {
        public let keys: [String]

        public init(_ keys: [String]) {
            self.keys = keys
        }
    }

    /// What a resolve takes for a unit: the Hub's values, the ones the record keeps, or a text written anew.
    public enum Choice: Sendable, Hashable {
        case hub
        case submitted
        /// One x-text column only; the text goes out with LF line ends in NFC (E7).
        case written(String)
    }

    /// Where a record stands, read from its last conflict.resolve in the Outbox.
    public enum State: Sendable, Hashable {
        case open
        /// A resolve is queued, or sent and its answer not yet read back by a pull.
        case sending
        /// The Hub refused the last resolve; restored says the restore sent with it was written all the same, so the
        /// Item left the trash without the values.
        case refused(Rejection, restored: Bool)
    }

    public enum Target: Sendable, Hashable {
        /// The entity the record was sent to, its name as a screen shows it, and whether it is in the trash.
        case shown(name: String?, inTrash: Bool)
        /// Gone: the values have nothing to go to, so resolving only closes the record.
        case gone
    }

    public struct UnitView: Sendable, Hashable {
        public let unit: Unit
        /// Each key as the Hub holds it, with this device's unfinished writes laid over; null when absent.
        public let hub: [String: JSONValue]
        /// Each key as the record keeps it: the to its Mutation submitted.
        public let submitted: [String: JSONValue]
        /// Whether the unit may be written anew: it is one x-text column.
        public let writable: Bool
    }

    public struct Record: Sendable, Hashable, Identifiable {
        public let id: String
        public let entity: MutableEntity
        public let entityID: String
        public let target: Target
        public let units: [UnitView]
        public let state: State

        /// Every Hub value shown, key by key: what a resolve of this record takes as seen.
        public var seen: [String: JSONValue] {
            units.reduce(into: [:]) { seen, unit in seen.merge(unit.hub) { _, shown in shown } }
        }
    }

    public enum Resolved: Sendable, Hashable {
        case queued
        /// The values taken would leave the Item in the trash breaking these rules; nothing was queued.
        case wouldBreak([ItemRule])
        /// The record is not open, or a resolve of it is on its way; nothing was queued.
        case notOpen
    }

    public init(db: StoreDatabase, wrote: @escaping () -> Void = {}) {}

    public static func units(_ keys: [String]) -> [Unit] {
        []
    }

    public func shown() throws -> [Record] {
        throw StoreError.refused("not built")
    }

    public func resolve(_ id: String, choices: [Unit: Choice], seen: [String: JSONValue]) throws -> Resolved {
        throw StoreError.refused("not built")
    }

    public static func shownValue(_ value: JSONValue) -> String {
        ""
    }
}
