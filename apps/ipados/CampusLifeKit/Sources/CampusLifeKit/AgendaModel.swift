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
        /// The Items with a check asked for that no drawing holds yet, as while a pass holds the store.
        public fileprivate(set) var storing: Set<String> = []
        /// A check, an uncheck or a 되돌리기 was not stored, as on a full disk, and the row is as it was (#205); the next
        /// press ends it.
        public fileprivate(set) var checkFailed = false
        /// Why the last read failed; what was read before still shows.
        public fileprivate(set) var unread: String?

        /// What the Item screen shows of id.
        public func shown(_ id: String) -> ItemShown {
            guard let items else { return .reading }
            return items[id].map(ItemShown.here) ?? .missing
        }
    }

    public enum ItemShown: Sendable, Hashable {
        case reading
        case here(UserData.ItemView)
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

    /// This device's last write of an Item's progress, and the values it and the writes before it went over. A row drawn
    /// before the write and still showing one of those is written over next as wrote, not as drawn: the Hub would answer
    /// the drawn value with a conflict against this device itself.
    private struct Own {
        let number: Int
        let over: Set<JSONValue>
        let wrote: JSONValue
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let data: UserData
    private let work: OrderedStoreWork
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSRecursiveLock()
    private var current: State
    private var own: [String: Own] = [:]
    /// How many reads and writes were asked for: the number of the last.
    private var asked = 0
    /// The number of the read that drew the items shown.
    private var drawn = 0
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

    /// Writes progress over what row showed, or over this device's own write that row does not show yet.
    func set(_ progress: ItemProgress, of row: AgendaList.Row, ended: @escaping @Sendable (Written) -> Void) {
        update { state in
            let last = own[row.itemID].flatMap { row.drawing < $0.number && $0.over.contains(row.shownProgress) ? $0 : nil }
            write(.string(progress.rawValue), to: row.itemID, over: last?.wrote ?? row.shownProgress, after: last, &state, ended: ended)
        }
    }

    /// Puts back the progress row showed before this device's check, over this device's last write of it.
    func putBack(_ row: AgendaList.Row, ended: @escaping @Sendable (Written) -> Void) {
        update { state in
            let last = own[row.itemID]
            let completed = JSONValue.string(ItemProgress.completed.rawValue)
            write(row.shownProgress, to: row.itemID, over: last?.wrote ?? completed, after: last, &state, ended: ended)
        }
    }

    /// Holding the lock.
    private func write(
        _ value: JSONValue, to itemID: String, over seen: JSONValue, after last: Own?, _ state: inout State,
        ended: @escaping @Sendable (Written) -> Void
    ) {
        asked += 1
        own[itemID] = Own(number: asked, over: (last?.over ?? []).union([seen]), wrote: value)
        state.checkFailed = false
        state.storing = storing()
        let data = data
        ask(asked, write: {
            try data.patch(EntityRef(entity: .item, id: itemID), [progressKey: value], seen: [progressKey: seen])
        }, ended: ended)
    }

    /// Holding the lock, so the numbers are in the order of the work.
    private func ask(
        _ number: Int, write: (@Sendable () throws -> Void)? = nil, ended: @escaping @Sendable (Written) -> Void = { _ in }
    ) {
        let data = data
        work.perform({ (written: write.map(Self.written), items: Result { try data.items() }) }, then: { [weak self] result in
            switch result {
            case .success(let done):
                self?.landed(number, done.written, done.items)
                if let written = done.written { ended(written) }
            case .failure(let error):
                self?.landed(number, write == nil ? nil : .failed, .failure(error))
                if write != nil { ended(.failed) }
            }
        })
    }

    /// written is nil for a read alone.
    private func landed(_ number: Int, _ written: Written?, _ items: Result<[UserData.ItemView], any Error>) {
        update { state in
            if written == .failed || written == .gone { own = own.filter { $0.value.number != number } }
            if written == .failed { state.checkFailed = true }
            switch items {
            case .success(let items):
                drawn = number
                state.items = Dictionary(items.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
                draw(items, &state)
            case .failure(let error):
                state.unread = "\(error)"
            }
            state.storing = storing()
        }
    }

    private func draw(_ items: [UserData.ItemView], _ state: inout State) {
        do {
            state.list = try AgendaList.of(items, today: state.today, drawing: drawn)
            state.unread = nil
        } catch {
            state.unread = "\(error)"
        }
    }

    private func storing() -> Set<String> {
        Set(own.filter { $0.value.number > drawn }.keys)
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

private let progressKey = "fields.progress"
private let millisecondsPerDay: Int64 = 86_400_000
