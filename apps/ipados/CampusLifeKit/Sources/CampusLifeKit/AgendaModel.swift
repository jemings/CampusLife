import Foundation
import Wire

/// What every window of "할 일" shows alike (#176 decision 1).
public final class AgendaModel: @unchecked Sendable {
    public struct State: Sendable {
        public fileprivate(set) var list: AgendaList?
        public fileprivate(set) var today: CalendarDate
        public fileprivate(set) var storing: Set<String> = []
        public fileprivate(set) var checkFailed = false
        public fileprivate(set) var unread: String?

        public func shown(_ id: String) -> ItemShown { .reading }
    }

    public enum ItemShown: Sendable, Hashable {
        case reading
        case here(UserData.ItemView)
        case missing
    }

    public var changed: (@Sendable () -> Void)?
    public let state = State(today: CalendarDate(daysSinceEpoch: 0))

    public init(data: UserData, work: OrderedStoreWork, now: @escaping @Sendable () -> Instant, timer: any PassTimer) {}

    public func window() -> AgendaWindow { AgendaWindow() }

    public func reload() {}

    public func lookAgain() {}
}
