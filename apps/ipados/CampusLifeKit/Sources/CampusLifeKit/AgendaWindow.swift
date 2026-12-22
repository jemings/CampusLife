import Foundation
import Wire

/// What one window of "할 일" has of its own (#176 decision 1).
public final class AgendaWindow: @unchecked Sendable {
    public struct State: Sendable, Hashable {
        public fileprivate(set) var openItem: String?
        public fileprivate(set) var lastCheck: Check?
    }

    public struct Check: Sendable, Hashable {
        public let row: AgendaList.Row
    }

    public var changed: (@Sendable () -> Void)?
    public let state = State()

    public func open(_ itemID: String) {}
    public func close() {}
    public func leave() {}
    public func check(_ row: AgendaList.Row) {}
    public func uncheck(_ row: AgendaList.Row) {}
    public func undoCheck() {}
}
