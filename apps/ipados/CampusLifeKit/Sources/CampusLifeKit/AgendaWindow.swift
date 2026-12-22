import Foundation
import Wire

/// What one window of "할 일" has of its own (#176 decision 1): the Item it has open, and the check it may take back.
/// The list under it is the device's (AgendaModel), and no window changes another's.
public final class AgendaWindow: @unchecked Sendable {
    public struct State: Sendable, Hashable {
        /// The Item open over the list; nil for the list.
        public fileprivate(set) var openItem: String?
        /// The check just made here, which "되돌리기" takes back; nil when there is none.
        public fileprivate(set) var lastCheck: Check?
    }

    /// "되돌리기" is "right after" its check (#117 decision 4) until a time on the clock, the screen left, or the next check
    /// in this window.
    public struct Check: Sendable, Hashable {
        /// The row as it was pressed: its progress is what "되돌리기" puts back.
        public let row: AgendaList.Row
        let until: Int64
        let press: Int
    }

    /// How long after a check "되돌리기" stays, as on Android.
    static let undoMilliseconds: Int64 = 10_000

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let model: AgendaModel
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSRecursiveLock()
    private var current = State()
    private var presses = 0

    init(model: AgendaModel, now: @escaping @Sendable () -> Instant, timer: any PassTimer) {
        self.model = model
        self.now = now
        self.timer = timer
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    public func open(_ itemID: String) {
        update { $0.openItem = itemID }
    }

    public func close() {
        update { $0.openItem = nil }
    }

    /// "할 일" is left in this window: the check is no longer "right after".
    public func leave() {
        update { $0.lastCheck = nil }
    }

    /// Marks row completed over the progress it showed.
    public func check(_ row: AgendaList.Row) {
        guard row.checkable, !row.checked else { return }
        let check = Check(row: row, until: now().millisecondsSinceEpoch + Self.undoMilliseconds, press: nextPress())
        update { $0.lastCheck = check }
        timer.after(milliseconds: Self.undoMilliseconds) { [weak self] in self?.forget(check) }
        model.set(.completed, of: row) { [weak self] written in
            if written != .stored { self?.forget(check) }
        }
    }

    /// Takes a completed row back to planned: in_progress or blocked before it is not known here (#117 decision 4).
    public func uncheck(_ row: AgendaList.Row) {
        guard row.checkable, row.checked else { return }
        update { $0.lastCheck = nil }
        model.set(.planned, of: row) { _ in }
    }

    /// Puts back the progress the last check here wrote over; a timer that ran late lets no late one through.
    public func undoCheck() {
        var last: Check?
        update { state in
            last = state.lastCheck
            state.lastCheck = nil
        }
        guard let last, now().millisecondsSinceEpoch < last.until else { return }
        model.putBack(last.row) { _ in }
    }

    private func nextPress() -> Int {
        lock.lock()
        defer { lock.unlock() }
        presses += 1
        return presses
    }

    private func forget(_ check: Check) {
        update { if $0.lastCheck == check { $0.lastCheck = nil } }
    }

    private func update(_ change: (inout State) -> Void) {
        lock.lock()
        change(&current)
        let changed = changed
        lock.unlock()
        changed?()
    }
}
