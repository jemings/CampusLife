import Foundation
import Wire

/// What every window of "할 일" shows alike (#176 decision 1): the list, today and a check that was not stored. The device
/// has one; what a window has of its own is in its AgendaWindow. Reads and writes go through work in the order they are
/// asked for (decision 4), numbered in that order, and each write is read back in the same hold of the store. The lock
/// guards only the state in memory and is never held while the store is read or written.
public final class AgendaModel: @unchecked Sendable {
    public struct State: Sendable {
        /// The Items shown, by id; nil until the first read.
        public fileprivate(set) var items: [String: UserData.ItemView]?
        /// The list of items on today; nil until the first read.
        public fileprivate(set) var list: AgendaList?
        /// Today in the display zone.
        public fileprivate(set) var today: CalendarDate
        /// The Items with a write asked for that has not ended yet, as while a pass holds the store.
        public fileprivate(set) var storing: Set<String> = []
        /// Any write has not ended yet, one of new Items too.
        public fileprivate(set) var isStoring = false
        /// The new Items whose save failed after their form was closed, in that order: until one is opened again or thrown away.
        public fileprivate(set) var lost: [NewItem] = []
        /// The presses that were not stored, as on a full disk, in their order (#205).
        fileprivate(set) var failures: [Failure] = []
        /// Why the last read failed; what was read before still shows.
        public fileprivate(set) var unread: String?
        /// The number of the read that drew the items shown.
        fileprivate var drawing = 0
        /// The last act on each Item, by its number, for as long as it can be taken back: "되돌리기" is of a check among them.
        fileprivate(set) var lastActs: Set<Int> = []

        /// What the Item screen shows of id.
        public func shown(_ id: String) -> ItemShown {
            guard let items else { return .reading }
            return items[id].map { .here(ItemDrawn(view: $0, drawing: drawing)) } ?? .missing
        }
    }

    /// An Item as one read of this model drew it, which an edit pressed on it goes over.
    public struct ItemDrawn: Sendable, Hashable {
        public let view: UserData.ItemView
        let drawing: Int

        /// What it shows at keys, null for none.
        func shown(_ keys: String...) -> Shown {
            let values = keys.map { ($0, UserData.value(at: $0, in: view.row)) }
            return Shown(itemID: view.id, title: view.title ?? "", values: Dictionary(uniqueKeysWithValues: values), drawing: drawing)
        }
    }

    /// The values some keys of an Item showed, as one read of this model drew them.
    struct Shown: Sendable, Hashable {
        let itemID: String
        let title: String
        let values: [String: JSONValue]
        let drawing: Int

        subscript(key: String) -> JSONValue { values[key] ?? .null }
    }

    /// One press: the title of its Item, and the number of the write it asked for, which tells two presses of one Item apart.
    public struct Press: Sendable, Hashable {
        public let title: String
        public let number: Int

        public init(title: String, number: Int) {
            self.title = title
            self.number = number
        }
    }

    /// A press on some keys of an Item, as it is kept once its write was not stored. It ends with the next press of that
    /// Item, and once the Item shows what was asked or is gone: then nothing the user wants is lost. So a check does once the
    /// Item is cancelled, as its row takes no press.
    struct Failure: Sendable {
        let itemID: String
        let press: Press
        /// The values the press asked for, by key.
        let asked: [String: JSONValue]
        /// It is a check, an uncheck or a 되돌리기 of a row, not an edit on the Item's screen.
        let isCheck: Bool
        /// A window showed it until "할 일" was left there.
        fileprivate(set) var seen = false

        /// Whether nothing is left to press for, as items show.
        fileprivate func isOver(in items: [String: UserData.ItemView]) -> Bool {
            guard let row = items[itemID]?.row else { return true }
            if isCheck, UserData.value(at: ItemEdits.progress, in: row) == .string(ItemProgress.cancelled.rawValue) { return true }
            return asked.allSatisfy { UserData.value(at: $0, in: row) == $1 }
        }
    }

    public enum ItemShown: Sendable, Hashable {
        case reading
        case here(ItemDrawn)
        /// This device does not have it (#117 decision 8).
        case missing
    }

    /// How a write ended (#205).
    enum Written: Sendable {
        case stored
        /// The Item left this device meanwhile, as to the trash on another; a new one's form went on in another window.
        case gone
        /// The form of a new Item made its Items before, from something else.
        case made
        case failed
    }

    /// Told the number of a press, and how its write ended.
    typealias Ended = @Sendable (Int, Written) -> Void

    /// One key of one Item.
    private struct Place: Hashable {
        let itemID: String
        let key: String
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let data: UserData
    private let work: OrderedStoreWork
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSRecursiveLock()
    private var current: State
    /// This device's presses on each key: an edit may have begun from a drawing any number of them ago.
    private var own: [Place: OwnPresses] = [:]
    /// The presses whose writes have not ended, by number: the Item of each, none for one that makes some, and what it tells as
    /// it ends.
    private var waiting: [Int: (itemID: String?, ended: Ended)] = [:]
    /// The new Items, by their ids, that were lost and are no more.
    private var over: Set<String> = []
    /// How many reads and writes were asked for: the number of the last.
    private var asked = 0
    private var looks = 0

    /// timer runs the turn of the day and the end of each window's "되돌리기".
    public init(data: UserData, work: OrderedStoreWork, now: @escaping @Sendable () -> Instant, timer: any PassTimer) {
        self.data = data
        self.work = work
        self.now = now
        self.timer = timer
        current = State(today: Self.day(now()))
        lookAgain()
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// The state of one window of its own.
    public func window() -> AgendaWindow {
        AgendaWindow(model: self, now: now, timer: timer)
    }

    /// Reads the Items again, as after a pass.
    public func reload() {
        update { _ in
            asked += 1
            ask(asked)
        }
    }

    /// Reads today from the clock again, as at midnight, when the clock or the zone is set, and as the app comes to the
    /// front, since a sleeping device's timer runs late; the list is bucketed anew on a new day with no Item changed.
    public func lookAgain() {
        let now = now()
        let today = Self.day(now)
        var look = 0
        update { state in
            looks += 1
            look = looks
            guard state.today != today else { return }
            state.today = today
            if let items = state.items { draw(Array(items.values), &state) }
        }
        timer.after(milliseconds: Self.untilMidnight(now)) { [weak self, look] in
            guard let self, self.isLast(look) else { return }
            self.lookAgain()
        }
    }

    /// Writes progress over what row showed, or over this device's own write that row does not show yet. Gives the number
    /// of the press.
    func set(_ progress: ItemProgress, of row: AgendaList.Row, ended: @escaping Ended = { _, _ in }) -> Int {
        press([ItemEdits.progress: .string(progress.rawValue)], over: Self.shown(row), isCheck: true, ended: ended)
    }

    /// 되돌리기 of the check number of row: puts back what that went over; nothing once it may not be taken back.
    func putBack(_ row: AgendaList.Row, check number: Int) {
        lock.lock()
        let undo = own[Place(itemID: row.itemID, key: ItemEdits.progress)]?.undo
        lock.unlock()
        guard let undo, undo.press == number else { return }
        _ = press([ItemEdits.progress: undo.putsBack], over: Self.shown(row), isCheck: true, undoes: number)
    }

    private static func shown(_ row: AgendaList.Row) -> Shown {
        Shown(itemID: row.itemID, title: row.title, values: [ItemEdits.progress: row.shownProgress], drawing: row.drawing)
    }

    /// What an edit pressed on shown goes over as things stand: what it shows, or this device's own writes since.
    func standing(_ shown: Shown) -> Shown {
        lock.lock()
        defer { lock.unlock() }
        let values = shown.values.map { key, value in
            (key, own[Place(itemID: shown.itemID, key: key)]?.standing(value, drawing: shown.drawing) ?? value)
        }
        return Shown(itemID: shown.itemID, title: shown.title, values: Dictionary(uniqueKeysWithValues: values), drawing: shown.drawing)
    }

    /// Writes changes, whose keys shown has, in one Mutation over what stands there as it is stored.
    func edit(_ changes: [String: JSONValue], over shown: Shown, ended: @escaping Ended = { _, _ in }) {
        _ = press(changes, over: shown, isCheck: false, ended: ended)
    }

    /// Makes items from new, all or none. ended is told how that went; one not stored that ended says is open nowhere any more
    /// is lost.
    func create(_ items: [ItemData], from new: NewItem, ended: @escaping @Sendable (Written) -> Bool) {
        update { state in
            asked += 1
            let told: Ended = { [weak self] _, written in self?.end(new, written, ended) }
            waiting[asked] = (nil, told)
            derive(&state)
            let data = data
            ask(asked) { try data.createAll(items, from: new.seed) }
        }
    }

    /// Asks for a new Item kept from before whether it was stored, behind the writes asked for before. ended is told as by
    /// create; of one that was not, only if it was kept as it was being stored.
    func recall(_ new: NewItem, ended: @escaping @Sendable (Written) -> Bool) {
        let data = data
        let items = (try? ItemCreate.items(new.draft).get()) ?? []
        work.perform({ try data.hasMade(items, from: new.seed) }, then: { [weak self] result in
            guard let self else { return }
            var isOver = false
            update { state in
                isOver = over.contains(new.id)
                state.lost.removeAll { $0.id == new.id }
            }
            // One the store cannot tell of may be saved again: it makes its Items once.
            switch try? result.get() {
            case true?: end(new, .stored, ended)
            // All that was typed went on in the other window.
            case false? where isOver: end(new, .stored, ended)
            // Closed meanwhile, one that was not being stored was thrown away.
            case false?: if new.saving == .storing { end(new, .made, ended) } else { _ = ended(.made) }
            case nil: if isOver { end(new, .gone, ended) } else if new.saving == .storing { end(new, .failed, ended) }
            }
        })
    }

    private func end(_ new: NewItem, _ written: Written, _ ended: (Written) -> Bool) {
        if !ended(written), written == .failed || written == .made { update { $0.lost.append(new.notStored(written)) } }
    }

    /// Takes new from the lost ones, opened again or thrown away: it is over, and does not come back with its first window.
    /// False when it is none of them.
    func drop(_ new: NewItem) -> Bool {
        var isLost = false
        update { state in
            isLost = state.lost.contains { $0.id == new.id }
            state.lost.removeAll { $0.id == new.id }
            if isLost { over.insert(new.id) }
        }
        return isLost
    }

    /// The failures of these presses were on screen until "할 일" was left there.
    func saw(_ presses: Set<Int>) {
        update { state in
            for index in state.failures.indices where presses.contains(state.failures[index].press.number) {
                state.failures[index].seen = true
            }
        }
    }

    private func press(
        _ changes: [String: JSONValue], over shown: Shown, isCheck: Bool, undoes: Int? = nil, ended: @escaping Ended = { _, _ in }
    ) -> Int {
        var number = 0
        update { state in
            asked += 1
            number = asked
            for (key, value) in changes {
                own[Place(itemID: shown.itemID, key: key), default: OwnPresses()].press(
                    number, to: value, on: shown[key], drawing: shown.drawing, undoes: undoes
                )
            }
            waiting[number] = (shown.itemID, ended)
            state.failures.removeAll { $0.itemID == shown.itemID }
            derive(&state)
            let lost = Failure(itemID: shown.itemID, press: Press(title: shown.title, number: number), asked: changes, isCheck: isCheck)
            ask(number, lost) { [self] in
                try learn(as: lost.press.number)
                try store(lost)
            }
        }
        return number
    }

    /// Holding the lock, so the numbers are in the order of the work: runs write, if any, and reads the Items again. lost is
    /// what a press leaves if it is not stored.
    private func ask(_ number: Int, _ lost: Failure? = nil, _ write: (@Sendable () throws -> Void)? = nil) {
        work.perform({ [self] in
            let written = write.map(Self.written)
            let items = Result {
                if lost == nil { try learn(as: number) }
                return try data.items()
            }
            return (written: written, items: items)
        }, then: { [weak self] result in
            switch result {
            case .success(let done): self?.landed(number, done.written, lost, done.items)
            case .failure(let error): self?.landed(number, write == nil ? nil : .failed, lost, .failure(error))
            }
        })
    }

    /// Between passes: what the Hub made of this device's writes since the last read.
    private func learn(as number: Int) throws {
        lock.lock()
        let sent = Set(own.values.flatMap(\.mutations))
        lock.unlock()
        let answers = try data.answers(to: sent)
        lock.lock()
        defer { lock.unlock() }
        for place in own.keys { own[place]?.learn(answers, at: place.key, read: number) }
    }

    /// Between passes, once those before it ended: writes what lost asks for. What it goes over is fixed only now, as a write
    /// before it may not have been stored, or not taken by the Hub, since it was pressed.
    private func store(_ lost: Failure) throws {
        let number = lost.press.number
        let item = EntityRef(entity: .item, id: lost.itemID)
        guard let shown = try data.shown(item), !shown.deleted else { throw StoreError.gone("item \(lost.itemID) is not shown") }
        let places = lost.asked.keys.map { Place(itemID: lost.itemID, key: $0) }
        var changes: [String: JSONValue] = [:], seen: [String: JSONValue] = [:]
        lock.lock()
        for place in places {
            guard let run = own[place]?.run(number, showing: UserData.value(at: place.key, in: shown.row)) else { continue }
            changes[place.key] = run.to
            seen[place.key] = run.from
        }
        lock.unlock()
        let mutation = try data.patch(item, changes, seen: seen)
        lock.lock()
        defer { lock.unlock() }
        for place in places { own[place]?.stored(number, as: mutation) }
    }

    /// written is nil for a read alone, and lost for any but a press.
    private func landed(_ number: Int, _ written: Written?, _ lost: Failure?, _ items: Result<[UserData.ItemView], any Error>) {
        var ended: Ended?
        update { state in
            ended = waiting.removeValue(forKey: number)?.ended
            if let lost, written == .failed || written == .gone {
                let places = lost.asked.keys.map { Place(itemID: lost.itemID, key: $0) }
                if written == .failed, places.contains(where: { own[$0]?.last == number }) { state.failures.append(lost) }
                for place in places { own[place]?.failed(number) }
            }
            switch items {
            case .success(let items):
                state.drawing = number
                let shown = Dictionary(items.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
                state.items = shown
                for place in own.keys {
                    if let row = shown[place.itemID]?.row { own[place]?.drew(UserData.value(at: place.key, in: row), read: number) }
                }
                state.failures.removeAll { $0.isOver(in: shown) }
                draw(items, &state)
            case .failure(let error):
                state.unread = "\(error)"
            }
            derive(&state)
        }
        if let written { ended?(number, written) }
    }

    private func draw(_ items: [UserData.ItemView], _ state: inout State) {
        do {
            state.list = try AgendaList.of(items, today: state.today, drawing: state.drawing)
            state.unread = nil
        } catch {
            state.unread = "\(error)"
        }
    }

    /// Holding the lock: what this device's presses say of the Items.
    private func derive(_ state: inout State) {
        state.storing = Set(waiting.values.compactMap(\.itemID))
        state.isStoring = !waiting.isEmpty
        state.lastActs = Set(own.values.compactMap { $0.undo?.press })
    }

    private static func written(_ write: () throws -> Void) -> Written {
        do {
            try write()
            return .stored
        } catch StoreError.gone {
            return .gone
        } catch ItemCreate.Refusal.made {
            return .made
        } catch {
            return .failed
        }
    }

    private func isLast(_ look: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return look == looks
    }

    private func update(_ change: (inout State) -> Void) {
        lock.lock()
        change(&current)
        let changed = changed
        lock.unlock()
        changed?()
    }

    private static func day(_ now: Instant) -> CalendarDate {
        CalendarDate(daysSinceEpoch: Int(wall(now) / millisecondsPerDay))
    }

    /// 1 to a whole day.
    private static func untilMidnight(_ now: Instant) -> Int64 {
        millisecondsPerDay - wall(now) % millisecondsPerDay
    }

    /// now on the display zone's clock, in milliseconds from 1970-01-01T00:00 there.
    private static func wall(_ now: Instant) -> Int64 {
        let date = Date(timeIntervalSince1970: TimeInterval(now.millisecondsSinceEpoch) / 1000)
        let zone = TimeZone(identifier: displayZone) ?? .current
        return now.millisecondsSinceEpoch + Int64(zone.secondsFromGMT(for: date)) * 1000
    }
}

private let millisecondsPerDay: Int64 = 86_400_000
