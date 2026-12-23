import Foundation
import Wire

/// What one window of "할 일" has of its own (#176 decision 1): the Item it has open, what is being edited there, and the
/// check it may take back. The list under it is the device's (AgendaModel), and no window changes another's.
///
/// The Item's edits are Android's ItemEditor (#117 decisions 6 and 9): each write goes over the value the screen drew,
/// the reminders as the array is held, in its own order, never as sorted for the screen; one the Hub would refuse is not
/// queued and says why; one the store fails leaves the value as drawn, keeps what was typed and is said (#205).
public final class AgendaWindow: @unchecked Sendable {
    public struct State: Sendable, Hashable {
        /// The Item open over the list; nil for the list.
        public fileprivate(set) var openItem: String?
        /// The check just made here; check(over:) says whether "되돌리기" still takes it back.
        public fileprivate(set) var lastCheck: Check?
        /// The due time being edited for the Item open; nil when none is.
        public fileprivate(set) var due: DueDraft?
        /// The reminder being added to the Item open; nil when none is.
        public fileprivate(set) var reminder: ReminderDraft?
        /// The form of a new Item open over the list; nil when none is.
        public fileprivate(set) var new: NewItem?
        /// The text of a form kept here that this build cannot read, until "할 일" was left after it said so.
        public fileprivate(set) var unreadable: String?
        /// Why the last edit here was not queued, until the next.
        public fileprivate(set) var refusal: ItemEdits.Refusal?
        /// "할 일" is the section on screen here.
        fileprivate var isEntered = false
        /// The presses whose failures were on the line here since "할 일" was entered.
        fileprivate var shown: Set<Int> = []

        /// "할 일" said so, and a window made again does not.
        fileprivate var isUnreadableSaid = false
        /// unreadable as the list says it: nil while an Item covers the list, or another section is on screen.
        public var unreadableLine: String? { isEntered && openItem == nil ? unreadable : nil }
        /// The text to keep for this window made again.
        public var kept: String? {
            if let new, new.isTyped { new.text } else if isUnreadableSaid { nil } else { unreadable }
        }

        /// The Item takes an edit of its reminders: not while its due time is edited, whose save moves the array it drew.
        fileprivate mutating func free(_ itemID: String) -> Bool {
            guard due?.itemID == itemID else { return true }
            refusal = .dueOpen
            return false
        }

        fileprivate mutating func endEdits() {
            due = nil
            reminder = nil
            refusal = nil
        }

        /// The check "되돌리기" takes back: the last one here, for as long as list says that it may.
        func check(over list: AgendaModel.State) -> Check? {
            lastCheck.flatMap { list.lastActs.contains($0.number) ? $0 : nil }
        }

        /// The failure the screen of the Item open says: the last of that Item not seen yet, a check of its row too.
        public func itemLine(over list: AgendaModel.State) -> Line? {
            guard isEntered, let openItem else { return nil }
            let failure = list.failures.last { $0.itemID == openItem && (!$0.seen || shown.contains($0.press.number)) }
            return failure.map { Line($0.answer, others: 0) }
        }

        /// The one line under the list, while the list is on screen: the later of the check to take back and the last
        /// failure not seen yet. One this window shows stays, though another that showed it was left.
        public func line(over list: AgendaModel.State) -> Line? {
            guard isEntered, openItem == nil else { return nil }
            let failures = list.failures.filter { !$0.seen || shown.contains($0.press.number) }
            let check = check(over: list)
            if let last = failures.last, last.press.number > check?.number ?? 0 {
                return Line(last.answer, others: failures.count - 1)
            }
            return check.map { Line($0.phase == .storing ? .storing($0.press) : .stored($0.press), others: failures.count) }
        }
    }

    /// How far the save of a draft is.
    public enum Saving: String, Sendable, Hashable, Codable {
        case notYet
        /// Until that write ends the draft takes no edit and no second save (#205).
        case storing
        /// The last save was not stored; the draft is as it was.
        case failed
    }

    /// The due time being edited for an Item, and whether its reminders move with it.
    public struct DueDraft: Sendable, Hashable {
        public let itemID: String
        public let allDay: Bool
        /// The Item had a due time already as the draft began, which its reminders can move with.
        public let isMove: Bool
        /// It had reminders this build can move.
        public let hasReminders: Bool
        /// What the input shows; of an all-day date the time says nothing.
        public fileprivate(set) var picked: DisplayedMinute
        public fileprivate(set) var movesReminders = true
        public fileprivate(set) var saving = Saving.notYet
        /// What the input showed as the draft began.
        let start: DisplayedMinute
        /// The due time and the reminders the screen drew as the draft began. A value another device wrote since is not
        /// taken in: the save goes out over these, and the Hub answers it with a conflict.
        let drawn: AgendaModel.Shown

        /// Whether closing the draft would lose something picked.
        public var isChanged: Bool { picked != start }
    }

    /// A reminder being added to an Item.
    public struct ReminderDraft: Sendable, Hashable {
        public let itemID: String
        public fileprivate(set) var picked: DisplayedMinute
        public fileprivate(set) var saving = Saving.notYet
        /// What the input showed as the draft began.
        let start: DisplayedMinute

        public var isChanged: Bool { picked != start }
    }

    public struct Line: Sendable, Hashable {
        public enum Answer: Sendable, Hashable {
            /// The check waits to be stored, and can be taken back.
            case storing(AgendaModel.Press)
            /// The check is stored, and can be taken back.
            case stored(AgendaModel.Press)
            /// The check pressed was not stored.
            case failed(AgendaModel.Press)
            /// The edit made on the Item's screen was not stored.
            case unsaved(AgendaModel.Press)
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

        /// The row as it was pressed. What "되돌리기" puts back is what the check went over as it was stored, drawn there or not.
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

    /// Opens the Item itemID over the list; what was being edited for another one ends, and for this one stays.
    public func open(_ itemID: String) {
        update { state in
            if state.openItem != itemID { state.endEdits() }
            if state.new?.isTyped != true { state.new = nil }
            state.openItem = itemID
        }
    }

    public func close() {
        update { state in
            state.endEdits()
            state.openItem = nil
        }
    }

    /// "할 일" comes on screen in this window.
    public func enter() {
        update { $0.isEntered = true }
    }

    /// The list of this window drew line under it, or the Item open its own.
    public func showed(_ line: Line?) {
        switch line?.answer {
        case .failed(let press)?, .unsaved(let press)?: update { if $0.isEntered { $0.shown.insert(press.number) } }
        case .storing?, .stored?, nil: break
        }
    }

    /// The list of this window drew that the form it kept cannot be read.
    public func showedUnreadable() {
        update { if $0.unreadableLine != nil { $0.isUnreadableSaid = true } }
    }

    /// "할 일" is no longer on screen in this window: the check is no longer "right after", and the failures its line said
    /// were seen. Nothing changes in a window that shows another section already.
    public func leave() {
        var seen: Set<Int> = []
        update { state in
            seen = state.shown
            if state.isUnreadableSaid { state.unreadable = nil }
            state.isEntered = false
            state.shown = []
            state.lastCheck = nil
            // One the user changed is there again as they come back.
            if state.due?.isChanged != true { state.due = nil }
            if state.reminder?.isChanged != true { state.reminder = nil }
            if state.new?.isTyped != true { state.new = nil }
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

    /// Puts back the progress the last check here went over; a timer that ran late lets no late one through.
    public func undoCheck() {
        var last: Check?
        update { state in
            last = state.check(over: model.state)
            state.lastCheck = nil
        }
        guard let last else { return }
        if case .stored(let until?) = last.phase, now().millisecondsSinceEpoch >= until { return }
        model.putBack(last.row, check: last.number)
    }

    // MARK: the Item open

    /// Sets the progress of item, none for nil.
    public func setProgress(_ progress: ItemProgress?, of item: AgendaModel.ItemDrawn) {
        update { state in
            state.refusal = nil
            model.edit([ItemEdits.progress: progress.map { .string($0.rawValue) } ?? .null], over: item.shown(ItemEdits.progress))
        }
    }

    /// Begins to add a reminder to item, at its due time if that is still to come.
    public func startReminder(of item: AgendaModel.ItemDrawn) {
        update { state in
            guard state.free(item.view.id) else { return }
            state.refusal = nil
            let now = now()
            let due = ItemEdits.dateValue(model.standing(item.shown(ItemEdits.due))[ItemEdits.due])
            let first = if case .at(let at)? = due, at > now { ItemEdits.minute(.at(at)) } else { ItemEdits.nextHour(after: now) }
            guard let first else { return }
            state.reminder = ReminderDraft(itemID: item.view.id, picked: first, start: first)
        }
    }

    public func pickReminder(_ picked: DisplayedMinute) {
        update { state in
            guard let draft = state.reminder, draft.saving != .storing else { return }
            state.reminder?.picked = picked
            state.refusal = nil
        }
    }

    public func cancelReminder() {
        update { state in
            state.reminder = nil
            state.refusal = nil
        }
    }

    /// Adds the reminder picked for item after its own; the draft closes once it is stored.
    public func addReminder(to item: AgendaModel.ItemDrawn) {
        update { state in
            guard let draft = state.reminder, draft.itemID == item.view.id, draft.saving != .storing, state.free(item.view.id) else { return }
            guard let at = draft.picked.instant else {
                state.refusal = .outOfYears
                return
            }
            var asked = draft
            asked.saving = .storing
            let isWritten = write(&state, item, { ItemEdits.added($0, at) }) { [weak self, asked] written in
                self?.update { state in
                    guard state.reminder == asked else { return }
                    if written == .failed { state.reminder?.saving = .failed } else { state.reminder = nil }
                }
            }
            if isWritten { state.reminder = asked }
        }
    }

    public func removeReminder(_ at: Instant, of item: AgendaModel.ItemDrawn) {
        update { state in
            guard state.free(item.view.id) else { return }
            _ = write(&state, item, { ItemEdits.removed($0, at) }) { _ in }
        }
    }

    /// Holding the lock: writes the reminders change makes of those item holds, over the array as it is held, or says why
    /// not. Ones this build cannot read are the Hub's to edit.
    private func write(
        _ state: inout State, _ item: AgendaModel.ItemDrawn, _ change: ([Instant]) -> Result<[Instant], ItemEdits.Refusal>,
        ended: @escaping @Sendable (AgendaModel.Written) -> Void
    ) -> Bool {
        let shown = item.shown(ItemEdits.reminders)
        guard let held = ItemEdits.held(model.standing(shown)[ItemEdits.reminders]) else { return false }
        switch change(held) {
        case .success(let reminders):
            state.refusal = nil
            model.edit([ItemEdits.reminders: ItemEdits.json(reminders)], over: shown) { _, written in ended(written) }
            return true
        case .failure(let why):
            state.refusal = why
            return false
        }
    }

    /// Begins to edit the due time of item from the one it shows, its reminders moving with it.
    public func startDue(of item: AgendaModel.ItemDrawn) {
        update { state in
            let drawn = item.shown(ItemEdits.due, ItemEdits.reminders)
            let standing = model.standing(drawn)
            let allDay = item.view.item?.allDay == true
            guard var start = ItemEdits.dateValue(standing[ItemEdits.due]).flatMap(ItemEdits.minute) ?? ItemEdits.nextHour(after: now()) else { return }
            if allDay { start.time = .midnight }
            state.due = DueDraft(
                itemID: item.view.id, allDay: allDay, isMove: standing[ItemEdits.due] != .null,
                hasReminders: ItemEdits.held(standing[ItemEdits.reminders])?.isEmpty == false, picked: start, start: start, drawn: drawn
            )
            state.reminder = nil
            state.refusal = nil
        }
    }

    public func pickDue(_ picked: DisplayedMinute) {
        update { state in
            guard let draft = state.due, draft.saving != .storing else { return }
            state.due?.picked = draft.allDay ? DisplayedMinute(date: picked.date, time: .midnight) : picked
            state.refusal = nil
        }
    }

    public func moveReminders(_ move: Bool) {
        update { if let draft = $0.due, draft.saving != .storing { $0.due?.movesReminders = move } }
    }

    /// Ends the edit of the due time; a save asked for still ends, and says so if it is not stored.
    public func cancelDue() {
        update { state in
            state.due = nil
            state.refusal = nil
        }
    }

    /// What saving the due time picked does now; nil while none is edited.
    public var dueChange: ItemEdits.DueChange? { state.due.map(change) }

    private func change(_ draft: DueDraft) -> ItemEdits.DueChange {
        if draft.isMove, !draft.isChanged { return .unchanged }
        // Another window of this device may have written these since the draft began.
        let standing = model.standing(draft.drawn)
        let drawn = ItemEdits.Drawn(due: standing[ItemEdits.due], reminders: standing[ItemEdits.reminders], allDay: draft.allDay)
        return ItemEdits.dueChange(draft.picked, over: drawn, move: draft.movesReminders)
    }

    /// Saves the due time picked in one patch with the reminders it moves, as the Hub's Item form does; one left as drawn
    /// writes nothing and closes the draft, which any other closes once it is stored.
    public func saveDue() {
        update { state in
            guard let draft = state.due, draft.saving != .storing else { return }
            state.refusal = nil
            switch change(draft) {
            case .unchanged where draft.isMove && !draft.isChanged:
                state.due = nil
            case .unchanged:
                // The one this device's writes leave there; the store says whether another device's is there instead.
                state.due = store([ItemEdits.due: model.standing(draft.drawn)[ItemEdits.due]], of: draft)
            case .refused(let why):
                state.refusal = why
            case .saves(let move):
                var changes: [String: JSONValue] = [ItemEdits.due: ItemEdits.json(move.to)]
                if let moved = move.reminders { changes[ItemEdits.reminders] = ItemEdits.json(moved) }
                state.due = store(changes, of: draft)
            }
        }
    }

    /// Gives draft as it is while changes are being stored; it closes once they are.
    private func store(_ changes: [String: JSONValue], of draft: DueDraft) -> DueDraft {
        var asked = draft
        asked.saving = .storing
        model.edit(changes, over: draft.drawn) { [weak self, asked] _, written in
            self?.update { state in
                guard state.due == asked else { return }
                if written == .failed { state.due?.saving = .failed } else { state.due = nil }
            }
        }
        return asked
    }

    // MARK: a new Item

    /// Opens the form of a new Item, blank.
    public func startNew() {
        update { if $0.new == nil { $0.new = ItemCreate.Draft(at: now()).map(NewItem.init) } }
    }

    /// Changes what is filled in, unless it is being stored.
    public func fill(_ change: (inout ItemCreate.Draft) -> Void) {
        update { state in
            guard var new = state.new, new.saving != .storing else { return }
            change(&new.draft)
            new.refusal = nil
            state.new = new
        }
    }

    public func addNewReminder() {
        fill { $0.addReminder(at: now()) }
    }

    /// Stores the Items of the form, all or none, and closes it once they are; or says why it makes none.
    public func saveNew() {
        update { state in
            guard var new = state.new, new.saving != .storing else { return }
            switch ItemCreate.items(new.draft) {
            case .failure(let why):
                new.refusal = why
                new.misses += 1
            case .success(let items):
                new.saving = .storing
                model.create(items, from: new) { [weak self, new] written in self?.ended(new, written) ?? false }
            }
            state.new = new
        }
    }

    /// Closes the form and throws away what is filled in. One being stored goes on, and is lost to be opened again if it
    /// fails.
    public func closeNew() {
        update { $0.new = nil }
    }

    /// Opens the form of a save that failed after it was closed, here or in another window, as it was filled in.
    public func reopen(_ lost: NewItem) {
        update { state in
            guard state.new == nil, model.drop(lost) else { return }
            state.new = lost
            // From here on it is this window's, and comes back with it: the first one's is over. It makes the same Items.
            state.new?.id = newID()
        }
    }

    /// Throws away one that is lost.
    public func drop(_ lost: NewItem) {
        _ = model.drop(lost)
    }

    /// The system made this window again: the form it kept as text comes back as it was, and closes if it was stored by then.
    public func restore(_ text: String) {
        update { state in
            guard state.new == nil else { return }
            guard let kept = NewItem(text: text) else { return state.unreadable = text }
            state.new = kept
            model.recall(kept) { [weak self] written in self?.ended(kept, written) ?? false }
        }
    }

    /// Closes the form of new once stored, or says why it is not, as when it was typed on since it came back, and lets it take
    /// typing again; false when it is not open here.
    private func ended(_ new: NewItem, _ written: AgendaModel.Written) -> Bool {
        var isOpen = false
        update { state in
            guard let open = state.new, open.id == new.id else { return }
            isOpen = true
            // Saved again since it came back: that save tells.
            if open.saving == .storing, new.saving != .storing { return }
            let isOver = written == .stored || written == .gone
            if isOver, open == new { return state.new = nil }
            if written == .gone { return }
            state.new = open.notStored(isOver ? .made : written)
            state.new?.misses += 1
        }
        return isOpen
    }

    // MARK: -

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

extension AgendaModel.Failure {
    /// How a line says it.
    fileprivate var answer: AgendaWindow.Line.Answer { isCheck ? .failed(press) : .unsaved(press) }
}
