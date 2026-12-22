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
        /// The presses that were not stored, as on a full disk, in their order (#205).
        fileprivate(set) var failures: [Failure] = []
        /// Why the last read failed; what was read before still shows.
        public fileprivate(set) var unread: String?
        /// The number of the read that drew the items shown.
        fileprivate var drawing = 0
        /// The checks, by their numbers, that "되돌리기" may still take back, in whichever window.
        fileprivate(set) var checks: Set<Int> = []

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
        /// The Item left this device meanwhile, as to the trash on another.
        case gone
        case failed
    }

    /// Told the number of a press, and how its write ended.
    typealias Ended = @Sendable (Int, Written) -> Void

    /// One key of one Item.
    private struct Place: Hashable {
        let itemID: String
        let key: String
    }

    /// One press on a key of an Item by this device. The list of them in their order says both what stands there, for the
    /// next write to go over, and whether the last act on a progress is a check, for "되돌리기" to take back.
    private struct Own {
        let number: Int
        /// What it was pressed on: a value, as the read drawing drew it.
        let shown: JSONValue
        let drawing: Int
        /// A check, an uncheck or a 되돌리기 of a row, not an edit on the Item's screen.
        let isCheck: Bool
        /// The check a 되돌리기 takes back.
        let undoes: Int?
        /// The value it goes over and the one it writes: as expected while it waits, and from its run on those of its
        /// Mutation.
        var from: JSONValue
        var wrote: JSONValue
        /// Once it is stored; nil for one that changed nothing.
        var mutation: String?
        /// Set once what it wrote stands no more.
        var out: Out?

        var changes: Bool { from != wrote }
    }

    /// Why what a press wrote does not stand.
    private struct Out {
        /// The number of the first read without it.
        let read: Int
        /// The Hub kept another device's value instead, so the press was made. Any other was not stored or was refused, and
        /// is as if it was never made.
        let isConflict: Bool
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let data: UserData
    private let work: OrderedStoreWork
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSRecursiveLock()
    private var current: State
    /// This device's presses on each key, in their order: an edit may have begun from a drawing any number of them ago.
    private var own: [Place: [Own]] = [:]
    /// The presses whose writes have not ended, by number, with what each tells as it ends.
    private var waiting: [Int: Ended] = [:]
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

    /// 되돌리기 of the check number of row: puts back what that went over, over this device's writes since.
    func putBack(_ row: AgendaList.Row, check number: Int) {
        lock.lock()
        let before = Self.before(number, own[Place(itemID: row.itemID, key: ItemEdits.progress)] ?? [])
        lock.unlock()
        guard let before else { return }
        _ = press([ItemEdits.progress: before], over: Self.shown(row), isCheck: true, undoes: number)
    }

    private static func shown(_ row: AgendaList.Row) -> Shown {
        Shown(itemID: row.itemID, title: row.title, values: [ItemEdits.progress: row.shownProgress], drawing: row.drawing)
    }

    /// What an edit pressed on shown goes over as things stand: what it shows, or this device's own writes since.
    func standing(_ shown: Shown) -> Shown {
        lock.lock()
        defer { lock.unlock() }
        return Shown(itemID: shown.itemID, title: shown.title, values: over(shown), drawing: shown.drawing)
    }

    /// Writes changes, whose keys shown has, in one Mutation over what stands there as it is stored.
    func edit(_ changes: [String: JSONValue], over shown: Shown, ended: @escaping Ended = { _, _ in }) {
        _ = press(changes, over: shown, isCheck: false, ended: ended)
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
                let place = Place(itemID: shown.itemID, key: key)
                var presses = own[place] ?? []
                presses.append(Own(
                    number: number, shown: shown[key], drawing: shown.drawing, isCheck: isCheck, undoes: undoes, from: shown[key], wrote: value
                ))
                Self.expect(presses.count - 1, &presses)
                own[place] = presses
            }
            waiting[number] = ended
            state.failures.removeAll { $0.itemID == shown.itemID }
            derive(&state)
            ask(number, Failure(itemID: shown.itemID, press: Press(title: shown.title, number: number), asked: changes, isCheck: isCheck))
        }
        return number
    }

    /// Holding the lock.
    private func over(_ shown: Shown) -> [String: JSONValue] {
        Dictionary(uniqueKeysWithValues: shown.values.map { key, value in
            (key, Self.over(value, drawing: shown.drawing, own[Place(itemID: shown.itemID, key: key)] ?? []))
        })
    }

    /// What stands where the read drawing drew value: that, taken on through the writes since for as long as each went over
    /// the one before. A value of another device breaks that off, so writing over it unseen is a conflict (D18).
    private static func over(_ value: JSONValue, drawing: Int, _ presses: some BidirectionalCollection<Own>) -> JSONValue {
        let changes = presses.filter(\.changes)
        var over = value
        // A write goes over what stands under any of these: its value, or that of a write over it that the Hub did not take.
        var names = [value]
        // What was drawn may be such a write itself.
        for press in changes.reversed() where press.number <= drawing && press.out?.read ?? .max > drawing {
            guard press.out != nil, press.wrote == over else { break }
            over = press.from
            names.append(over)
        }
        for press in changes where press.number > drawing && names.contains(press.from) {
            if press.out == nil {
                over = press.wrote
                names = []
            }
            names.append(press.wrote)
        }
        return over
    }

    /// What 되돌리기 of the check number puts back: what that went over, as things stand now. nil once it takes nothing back,
    /// as the check does not stand, or an edit on the Item's screen or another device's value came after it (#238 F1, R3).
    private static func before(_ number: Int, _ presses: some BidirectionalCollection<Own>) -> JSONValue? {
        let made = presses.filter { $0.out?.isConflict ?? true }
        guard let check = made.firstIndex(where: { $0.number == number }), made[check...].allSatisfy({ $0.isCheck && $0.out == nil })
        else { return nil }
        // A check that changed nothing repeats the press that did.
        guard let wrote = made[...check].last(where: \.changes), wrote.out == nil, wrote.wrote == made[check].wrote else { return nil }
        let before = over(wrote.shown, drawing: wrote.drawing, presses.prefix { $0.number < wrote.number })
        return before == wrote.wrote ? nil : before
    }

    /// Fixes what the press at index, which waits, goes over as things stand, and what it writes if it is a 되돌리기: nothing
    /// once its check takes nothing back.
    private static func expect(_ index: Int, _ presses: inout [Own]) {
        let press = presses[index]
        presses[index].from = over(press.shown, drawing: press.drawing, presses[..<index])
        if let check = press.undoes { presses[index].wrote = before(check, presses[..<index]) ?? presses[index].from }
    }

    /// Holding the lock, so the numbers are in the order of the work. lost names what the write asks for, and is what it
    /// leaves if it is not stored; nil for a read alone.
    private func ask(_ number: Int, _ lost: Failure? = nil) {
        work.perform({ [self] in
            let written = lost.map { lost in
                Self.written {
                    try learn(as: number)
                    try store(lost)
                }
            }
            let items = Result {
                if lost == nil { try learn(as: number) }
                return try data.items()
            }
            return (written: written, items: items)
        }, then: { [weak self] result in
            switch result {
            case .success(let done): self?.landed(number, done.written, lost, done.items)
            case .failure(let error): self?.landed(number, lost == nil ? nil : .failed, lost, .failure(error))
            }
        })
    }

    /// Between passes: what the Hub answered since the last read that it did not take stands no more from the read number on.
    private func learn(as number: Int) throws {
        lock.lock()
        let sent = Set(own.values.joined().filter { $0.out == nil }.compactMap(\.mutation))
        lock.unlock()
        let answers = try data.answers(to: sent)
        lock.lock()
        defer { lock.unlock() }
        drop { key, press in
            guard let answer = press.mutation.flatMap({ answers[$0] }) else { return nil }
            return switch answer.result {
            case .rejected: Out(read: number, isConflict: false)
            case .conflict where answer.appliedFields?.contains(key) != true: Out(read: number, isConflict: true)
            default: nil
            }
        }
    }

    /// Between passes, once those before it ended: writes what lost asks for. What it goes over is fixed only now, as a write
    /// before it may not have been stored, or not taken by the Hub, since it was pressed.
    private func store(_ lost: Failure) throws {
        let number = lost.press.number
        let places = lost.asked.keys.map { Place(itemID: lost.itemID, key: $0) }
        var changes: [String: JSONValue] = [:], seen: [String: JSONValue] = [:]
        lock.lock()
        for place in places {
            guard let press = own[place]?.last(where: { $0.number == number }) else { continue }
            changes[place.key] = press.wrote
            seen[place.key] = press.from
        }
        lock.unlock()
        let mutation = try data.patch(EntityRef(entity: .item, id: lost.itemID), changes, seen: seen)
        lock.lock()
        defer { lock.unlock() }
        for place in places {
            if let index = own[place]?.lastIndex(where: { $0.number == number }) { own[place]?[index].mutation = mutation }
        }
    }

    /// Holding the lock: the presses that out gives a reason for stand no more, and those that wait go over what stands
    /// without them.
    private func drop(_ out: (_ key: String, Own) -> Out?) {
        for (place, before) in own {
            var presses = before
            for index in presses.indices where presses[index].out == nil { presses[index].out = out(place.key, presses[index]) }
            for index in presses.indices where waiting[presses[index].number] != nil { Self.expect(index, &presses) }
            own[place] = presses
        }
    }

    /// written and lost are nil for a read alone.
    private func landed(_ number: Int, _ written: Written?, _ lost: Failure?, _ items: Result<[UserData.ItemView], any Error>) {
        var ended: Ended?
        update { state in
            ended = waiting.removeValue(forKey: number)
            if written == .failed, let lost, lost.asked.keys.contains(where: { own[Place(itemID: lost.itemID, key: $0)]?.last?.number == number }) {
                state.failures.append(lost)
            }
            if written == .failed || written == .gone {
                drop { _, press in press.number == number ? Out(read: number, isConflict: false) : nil }
            }
            switch items {
            case .success(let items):
                state.drawing = number
                let shown = Dictionary(items.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
                state.items = shown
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
        state.storing = Set(own.filter { $0.value.contains { waiting[$0.number] != nil } }.keys.map(\.itemID))
        state.checks = []
        for presses in own.values {
            state.checks.formUnion(presses.map(\.number).filter { Self.before($0, presses) != nil })
        }
    }

    private static func written(_ write: () throws -> Void) -> Written {
        do {
            try write()
            return .stored
        } catch StoreError.gone {
            return .gone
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
