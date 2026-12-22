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
        /// The number of the failure that was on screen as "할 일" was last left here.
        fileprivate var leftFailure: Int?

        /// The one line under the list. A check that was not stored comes before one that can be taken back: it is the one
        /// the user has to do again.
        public func line(over list: AgendaModel.State) -> Line? {
            if let failure = list.checkFailed, failure.number != leftFailure {
                return .failed(AgendaModel.Press(title: failure.title, number: 0))
            }
            return lastCheck.map {
                let press = AgendaModel.Press(title: $0.row.title, number: 0)
                return $0.phase == .storing ? .storing(press) : .stored(press)
            }
        }
    }

    public enum Line: Sendable, Hashable {
        /// The check waits to be stored, and can be taken back.
        case storing(AgendaModel.Press)
        /// The check is stored, and can be taken back.
        case stored(AgendaModel.Press)
        /// What was pressed was not stored.
        case failed(AgendaModel.Press)
    }

    /// "되돌리기" is "right after" its check (#117 decision 4): while it waits to be stored, and from then until a time on the
    /// clock, the screen left, or the next check in this window.
    public struct Check: Sendable, Hashable {
        enum Phase: Sendable, Hashable {
            case storing
            /// until is nil while a screen reader is on.
            case stored(until: Int64?)
        }

        /// The row as it was pressed: its progress is what "되돌리기" puts back.
        public let row: AgendaList.Row
        let press: Int
        fileprivate(set) var phase = Phase.storing
    }

    /// How long after a check is stored "되돌리기" stays, as on Android.
    static let undoMilliseconds: Int64 = 10_000

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let model: AgendaModel
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSRecursiveLock()
    private var current = State()
    private var presses = 0
    private var timed = true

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

    /// "할 일" comes on screen in this window.
    public func enter() {}

    /// The list of this window drew line under it.
    public func showed(_ line: Line?) {}

    /// "할 일" is left in this window: the check is no longer "right after", and the line of one not stored was seen.
    public func leave() {
        let failure = model.state.checkFailed
        update { state in
            state.lastCheck = nil
            state.leftFailure = failure?.number
        }
    }

    /// Whether a screen reader is on: with one, the way to "되돌리기" may take longer than its while, so no time ends it.
    public func screenReader(isOn: Bool) {
        update { state in
            guard timed == isOn else { return }
            timed = !isOn
            if let check = state.lastCheck, check.phase != .storing { begin(check, &state) }
        }
    }

    /// Marks row completed over the progress it showed.
    public func check(_ row: AgendaList.Row) {
        guard row.checkable, !row.checked else { return }
        let check = Check(row: row, press: nextPress())
        update { $0.lastCheck = check }
        model.set(.completed, of: row) { [weak self] written in self?.ended(check, written) }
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
        guard let last else { return }
        if case .stored(let until?) = last.phase, now().millisecondsSinceEpoch >= until { return }
        model.putBack(last.row) { _ in }
    }

    /// A check taken back, or left, meanwhile stays so.
    private func ended(_ check: Check, _ written: AgendaModel.Written) {
        update { state in
            guard state.lastCheck == check else { return }
            if written == .stored { begin(check, &state) } else { state.lastCheck = nil }
        }
    }

    /// Holding the lock: check is stored, and its while begins now.
    private func begin(_ check: Check, _ state: inout State) {
        var stored = check
        stored.phase = .stored(until: timed ? now().millisecondsSinceEpoch + Self.undoMilliseconds : nil)
        state.lastCheck = stored
        guard timed else { return }
        timer.after(milliseconds: Self.undoMilliseconds) { [weak self, stored] in self?.forget(stored) }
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
