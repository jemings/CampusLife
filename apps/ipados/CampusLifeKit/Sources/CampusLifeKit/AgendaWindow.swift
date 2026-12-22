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
        /// "할 일" is the section on screen here.
        fileprivate var isEntered = false
        /// The presses whose failures were on the line here since "할 일" was entered.
        fileprivate var shown: Set<Int> = []

        /// The one line under the list, while the list is on screen: the later of the check to take back and the last
        /// failure not seen yet. One this window shows stays, though another that showed it was left.
        public func line(over list: AgendaModel.State) -> Line? {
            guard isEntered, openItem == nil else { return nil }
            let failures = list.failures.filter { !$0.seen || shown.contains($0.press.number) }
            if let last = failures.last, last.press.number > lastCheck?.number ?? 0 {
                return Line(.failed(last.press), others: failures.count - 1)
            }
            return lastCheck.map { Line($0.phase == .storing ? .storing($0.press) : .stored($0.press), others: failures.count) }
        }
    }

    public struct Line: Sendable, Hashable {
        public enum Answer: Sendable, Hashable {
            /// The check waits to be stored, and can be taken back.
            case storing(AgendaModel.Press)
            /// The check is stored, and can be taken back.
            case stored(AgendaModel.Press)
            /// What was pressed was not stored.
            case failed(AgendaModel.Press)
        }

        public let answer: Answer
        /// The failures this window has still to say or says already, but for the one that answer names.
        public let others: Int

        public init(_ answer: Answer, others: Int) {
            self.answer = answer
            self.others = others
        }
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
        /// The number of the write that ends the press.
        let number: Int
        fileprivate(set) var phase = Phase.storing

        var press: AgendaModel.Press { AgendaModel.Press(title: row.title, number: number) }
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
    public func enter() {
        update { $0.isEntered = true }
    }

    /// The list of this window drew line under it.
    public func showed(_ line: Line?) {
        guard case .failed(let press)? = line?.answer else { return }
        update { if $0.isEntered { $0.shown.insert(press.number) } }
    }

    /// "할 일" is no longer on screen in this window: the check is no longer "right after", and the failures its line said
    /// were seen. Nothing changes in a window that shows another section already.
    public func leave() {
        var seen: Set<Int> = []
        update { state in
            seen = state.shown
            state.isEntered = false
            state.shown = []
            state.lastCheck = nil
        }
        if !seen.isEmpty { model.saw(seen) }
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
        // Within the update, so the end of the write finds the check.
        update { state in
            let number = model.set(.completed, of: row) { [weak self] number, written in self?.ended(number, written) }
            state.lastCheck = Check(row: row, number: number)
        }
    }

    /// Takes a completed row back to planned: in_progress or blocked before it is not known here (#117 decision 4).
    public func uncheck(_ row: AgendaList.Row) {
        guard row.checkable, row.checked else { return }
        update { $0.lastCheck = nil }
        _ = model.set(.planned, of: row)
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
        model.putBack(last.row)
    }

    /// A check taken back, or left, meanwhile stays so.
    private func ended(_ number: Int, _ written: AgendaModel.Written) {
        update { state in
            guard let check = state.lastCheck, check.number == number, check.phase == .storing else { return }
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
