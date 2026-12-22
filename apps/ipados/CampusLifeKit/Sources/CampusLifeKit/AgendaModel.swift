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
        /// By Item, the checks, unchecks and 되돌리기 of it by this device that stand, since the last progress it chose on the
        /// Item's screen: what "되돌리기" may still take back, in whichever window.
        fileprivate(set) var checks: [String: Set<Int>] = [:]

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

    /// Told the number of the write that ended a press, and how it ended.
    typealias Ended = @Sendable (Int, Written) -> Void

    /// One key of one Item.
    private struct Place: Hashable {
        let itemID: String
        let key: String
    }

    /// One write of a key of an Item by this device, from its press on. What was drawn before it and shows from is written
    /// over next as wrote, not as drawn: the Hub would answer the drawn value with a conflict against this device itself.
    private struct Own {
        let number: Int
        /// What it was pressed on: a value, as the read drawing drew it.
        let shown: JSONValue
        let drawing: Int
        let wrote: JSONValue
        let isCheck: Bool
        /// The value it goes over: as expected while it waits, and from its run on the seen it went out with.
        var from: JSONValue
        /// Once it is stored; nil for one that changed nothing.
        var mutation: String?
        /// Set once it stands no more, as it was not stored or the Hub refused it: the number of the first read without it.
        var dropped: Int?
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let data: UserData
    private let work: OrderedStoreWork
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSRecursiveLock()
    private var current: State
    /// This device's writes of each key, in their order: an edit may have begun from a drawing any number of them ago.
    private var own: [Place: [Own]] = [:]
    /// The writes that have not ended, by number, with what each tells as it ends.
    private var waiting: [Int: [Ended]] = [:]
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
    /// of the write that ends the press.
    func set(_ progress: ItemProgress, of row: AgendaList.Row, ended: @escaping Ended = { _, _ in }) -> Int {
        let shown = Shown(itemID: row.itemID, title: row.title, values: [ItemEdits.progress: row.shownProgress], drawing: row.drawing)
        return press([ItemEdits.progress: .string(progress.rawValue)], over: shown, isCheck: true, ended: ended)
    }

    /// Puts back the progress row showed before this device's check, over this device's writes since.
    func putBack(_ row: AgendaList.Row) {
        let shown = Shown(itemID: row.itemID, title: row.title, values: [ItemEdits.progress: row.shownProgress], drawing: row.drawing)
        _ = press([ItemEdits.progress: row.shownProgress], over: shown, isCheck: true, ended: { _, _ in })
    }

    /// What an edit pressed on shown goes over as things stand: what it shows, or this device's own writes since.
    func standing(_ shown: Shown) -> Shown {
        lock.lock()
        defer { lock.unlock() }
        return Shown(itemID: shown.itemID, title: shown.title, values: over(shown).mapValues(\.value), drawing: shown.drawing)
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

    /// What a press of a key goes over, and the number of the write of this device that wrote it; nil for a value drawn.
    private struct Over {
        var value: JSONValue
        var written: Int?
    }

    /// Asks for changes. What one write before still waits to write is not asked for again: this press ends as that one does.
    private func press(_ changes: [String: JSONValue], over shown: Shown, isCheck: Bool, ended: @escaping Ended) -> Int {
        var number = 0
        update { state in
            let over = over(shown).filter { changes[$0.key] != nil }
            let writers = Set(over.values.map(\.written))
            if changes == over.mapValues(\.value), writers.count == 1, let same = writers.first ?? nil, waiting[same] != nil {
                waiting[same]?.append(ended)
                number = same
                return
            }
            asked += 1
            number = asked
            for (key, value) in changes {
                own[Place(itemID: shown.itemID, key: key), default: []].append(Own(
                    number: number, shown: shown[key], drawing: shown.drawing, wrote: value, isCheck: isCheck, from: over[key]?.value ?? .null
                ))
            }
            waiting[number] = [ended]
            state.failures.removeAll { $0.itemID == shown.itemID }
            derive(&state)
            ask(number, Failure(itemID: shown.itemID, press: Press(title: shown.title, number: number), asked: changes, isCheck: isCheck))
        }
        return number
    }

    /// Holding the lock.
    private func over(_ shown: Shown) -> [String: Over] {
        Dictionary(uniqueKeysWithValues: shown.values.map { key, value in
            (key, Self.over(value, drawing: shown.drawing, own[Place(itemID: shown.itemID, key: key)] ?? []))
        })
    }

    /// What stands where the read drawing drew value: that, taken on through writes since for as long as each went over the
    /// one before. A value of another device breaks that off, so writing over it unseen is a conflict (D18).
    private static func over(_ value: JSONValue, drawing: Int, _ writes: some BidirectionalCollection<Own>) -> Over {
        var over = Over(value: value, written: nil)
        // What was drawn may be this device's own, which the Hub refused since: it still has what that went over.
        for write in writes.reversed() where write.number <= drawing && write.dropped ?? .max > drawing {
            guard write.dropped != nil, write.wrote == over.value else { break }
            over.value = write.from
        }
        for write in writes where write.number > drawing && write.dropped == nil && write.from == over.value {
            over = Over(value: write.wrote, written: write.number)
        }
        return over
    }

    /// Holding the lock, so the numbers are in the order of the work. lost names what the write asks for, and is what it
    /// leaves if it is not stored; nil for a read alone.
    private func ask(_ number: Int, _ lost: Failure? = nil) {
        work.perform({ [self] in
            let refusals = Result { try dropRefused(as: number) }
            let written = lost.map { lost in
                Self.written {
                    try refusals.get()
                    try store(lost)
                }
            }
            return (written: written, items: Result { try data.items() })
        }, then: { [weak self] result in
            switch result {
            case .success(let done): self?.landed(number, done.written, lost, done.items)
            case .failure(let error): self?.landed(number, lost == nil ? nil : .failed, lost, .failure(error))
            }
        })
    }

    /// Between passes: the writes the Hub refused since the last read stand no more from the read number on.
    private func dropRefused(as number: Int) throws {
        lock.lock()
        let sent = Set(own.values.joined().filter { $0.dropped == nil }.compactMap(\.mutation))
        lock.unlock()
        let refused = try data.refused(sent)
        if refused.isEmpty { return }
        lock.lock()
        defer { lock.unlock() }
        drop(as: number) { $0.mutation.map(refused.contains) ?? false }
    }

    /// Between passes, once those before it ended: writes what lost asks for. Its seen is fixed only now, as a write before
    /// it may not have been stored, or been refused, since it was pressed.
    private func store(_ lost: Failure) throws {
        let number = lost.press.number
        let places = lost.asked.keys.map { Place(itemID: lost.itemID, key: $0) }
        lock.lock()
        let seen = places.map { place in (place.key, own[place]?.last { $0.number == number }?.from ?? .null) }
        lock.unlock()
        let mutation = try data.patch(EntityRef(entity: .item, id: lost.itemID), lost.asked, seen: Dictionary(uniqueKeysWithValues: seen))
        lock.lock()
        defer { lock.unlock() }
        for place in places {
            for index in own[place, default: []].indices where own[place]?[index].number == number { own[place]?[index].mutation = mutation }
        }
    }

    /// Holding the lock: the writes that gone says stand no more from the read number on, and those that wait go over what
    /// stands without them.
    private func drop(as number: Int, _ gone: (Own) -> Bool) {
        for (place, before) in own {
            var writes = before
            for index in writes.indices where writes[index].dropped == nil && gone(writes[index]) { writes[index].dropped = number }
            for index in writes.indices where waiting[writes[index].number] != nil {
                let write = writes[index]
                writes[index].from = Self.over(write.shown, drawing: write.drawing, writes[..<index]).value
            }
            own[place] = writes
        }
    }

    /// written and lost are nil for a read alone.
    private func landed(_ number: Int, _ written: Written?, _ lost: Failure?, _ items: Result<[UserData.ItemView], any Error>) {
        var told: [Ended] = []
        update { state in
            told = waiting.removeValue(forKey: number) ?? []
            if written == .failed, let lost, lost.asked.keys.contains(where: { own[Place(itemID: lost.itemID, key: $0)]?.last?.number == number }) {
                state.failures.append(lost)
            }
            if written == .failed || written == .gone { drop(as: number) { $0.number == number } }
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
        if let written { told.forEach { $0(number, written) } }
    }

    private func draw(_ items: [UserData.ItemView], _ state: inout State) {
        do {
            state.list = try AgendaList.of(items, today: state.today, drawing: state.drawing)
            state.unread = nil
        } catch {
            state.unread = "\(error)"
        }
    }

    /// Holding the lock: what this device's writes say of the Items.
    private func derive(_ state: inout State) {
        state.storing = Set(own.filter { $0.value.contains { waiting[$0.number] != nil } }.keys.map(\.itemID))
        state.checks = [:]
        for (place, writes) in own where place.key == ItemEdits.progress {
            let standing = writes.filter { $0.dropped == nil }
            state.checks[place.itemID] = Set(standing.reversed().prefix { $0.isCheck }.map(\.number))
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
