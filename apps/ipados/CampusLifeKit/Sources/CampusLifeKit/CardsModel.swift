import Foundation
import Wire

/// What every window of "카드 복습" shows alike (#210 decision 4): the cards, today, and the answers on their way to the store.
/// The device has one; the course chosen and the review going on are a window's (CardsWindow). An answer is taken at once and
/// stored in the order pressed as soon as a pass lets the store go (decision 5); the cards are read through a snapshot, which
/// waits for none. The lock guards only the state in memory and is never held while the store is read or written.
public final class CardsModel: @unchecked Sendable {
    public struct State: Sendable {
        /// Nil until the first read.
        fileprivate(set) var cards: Cards?
        /// Today in the display zone.
        public fileprivate(set) var today: CalendarDate
        fileprivate(set) var kept: [Kept] = []
        /// This iPad's clock is so far past the Hub's that an answer given now would be refused, as far as is known.
        public fileprivate(set) var isDeviceAhead = false
        /// Why the last read failed; what was read before still shows.
        public fileprivate(set) var unread: String?
        /// How many cards the store has as due today, of every course; none while they are read again.
        public fileprivate(set) var dueToday = 0

        /// Answers wait for the store: one not in it when the process ends is lost.
        public var isStoring: Bool { kept.contains { $0.phase == .waiting } }
        /// How many answers are not in the cards as shown yet.
        public var storing: Int { kept.count { $0.phase.isStoring } }
        /// How many the store failed, as on a full disk. Each goes once its card is answered anew in the same review.
        public var failed: Int { kept.count { $0.phase == .failed } }
        /// How often the store failed one, to tell a failure from the one before it.
        public fileprivate(set) var failures = 0
        /// Those whose card had left this iPad before they were stored.
        public var gone: [Gone] { kept.filter { $0.phase == .gone }.map { Gone(id: $0.number, front: $0.answer.front) } }

        fileprivate mutating func count() {
            dueToday = cards.map { Deck($0, today: today).dueInAll } ?? 0
        }

        func deck(course: String?) -> Deck? {
            cards.map { Deck($0, today: today, course: course, waiting: kept.filter { $0.phase.isStoring }.map(\.answer.recall)) }
        }
    }

    /// An answer not stored, as its card front was deleted meanwhile.
    public struct Gone: Sendable, Hashable, Identifiable {
        public let id: Int
        public let front: String
    }

    /// An answer until the cards as shown have it, or the user knows that it is not stored.
    struct Kept: Sendable {
        enum Phase: Sendable {
            case waiting
            /// In the store, and not read back yet.
            case stored
            case failed
            case gone

            var isStoring: Bool { self == .waiting || self == .stored }
        }

        let number: Int
        let answer: Recalls.Answer
        var phase = Phase.waiting
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let data: Recalls
    private let writes: OrderedStoreWork
    private let reads: OrderedStoreWork
    private let hub: HubClock
    private let now: @Sendable () -> Instant
    private let timer: any PassTimer
    private let lock = NSLock()
    private var current: State
    /// Weak, as a window closed is not told any more.
    private var windows: [() -> CardsWindow?] = []
    private var answered = 0
    private var looks = 0
    /// A write is asked for that has not taken the answers that wait yet.
    private var isAsked = false

    /// gate holds the store between passes. timer runs the turn of the day.
    public convenience init(
        data: Recalls, gate: any StoreGate, hub: HubClock, now: @escaping @Sendable () -> Instant, timer: any PassTimer
    ) {
        self.init(data: data, writes: OrderedStoreWork(gate: gate), reads: OrderedStoreWork(gate: Ungated()), hub: hub, now: now, timer: timer)
    }

    init(
        data: Recalls, writes: OrderedStoreWork, reads: OrderedStoreWork, hub: HubClock, now: @escaping @Sendable () -> Instant,
        timer: any PassTimer
    ) {
        self.data = data
        self.writes = writes
        self.reads = reads
        self.hub = hub
        self.now = now
        self.timer = timer
        current = State(today: now().seoulDay)
        hub.changed = { [weak self] in self?.lookAtTheClock() }
        data.follow { [weak self] in self?.reload() }
        lookAgain()
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// The state of one window of its own.
    public func window() -> CardsWindow {
        let window = CardsWindow(model: self, now: now)
        lock.lock()
        windows.removeAll { $0() == nil }
        windows.append { [weak window] in window }
        lock.unlock()
        return window
    }

    /// Reads the cards again, as after a pass.
    public func reload() {
        reads.perform({ [self] in
            // Before the cards, so that they have every one of these.
            let stored = Set(state.kept.filter { $0.phase == .stored }.map(\.number))
            return (cards: try data.cards(), stored: stored)
        }, then: { [weak self] in self?.landed($0) })
    }

    private func landed(_ read: Result<(cards: Cards, stored: Set<Int>), any Error>) {
        update { state in
            switch read {
            case .success(let read):
                state.cards = read.cards
                state.kept.removeAll { read.stored.contains($0.number) }
                state.unread = nil
                state.count()
            case .failure(let error):
                state.unread = "\(error)"
            }
        }
    }

    /// Reads today from the clock again, as at midnight, when the clock is set, and as the app comes to the front.
    public func lookAgain() {
        let now = now()
        var look = 0
        update { state in
            looks += 1
            look = looks
            state.isDeviceAhead = hub.isDeviceAhead
            guard state.today != now.seoulDay else { return }
            state.today = now.seoulDay
            state.count()
        }
        timer.after(milliseconds: now.millisecondsToMidnight) { [weak self, look] in
            guard let self, self.isLast(look) else { return }
            self.lookAgain()
        }
    }

    private func lookAtTheClock() {
        if hub.isDeviceAhead != state.isDeviceAhead { update { $0.isDeviceAhead = hub.isDeviceAhead } }
    }

    // MARK: answers

    /// Takes answer: it is kept here until it is stored. One not stored gives way to it only when both are one recall, of the
    /// same review and card: another review's counts on its own.
    func take(_ answer: Recalls.Answer) {
        update { state in
            state.kept.removeAll { !$0.phase.isStoring && $0.answer.recall.id == answer.recall.id }
            answered += 1
            state.kept.append(Kept(number: answered, answer: answer))
        }
        store()
    }

    /// "다시 저장" of the answers the store failed.
    public func storeAgain() {
        update { state in
            for index in state.kept.indices where state.kept[index].phase == .failed { state.kept[index].phase = .waiting }
        }
        store()
    }

    /// The user read that the answers gone were not stored.
    public func forget(_ gone: [Gone]) {
        let read = Set(gone.map(\.id))
        update { $0.kept.removeAll { $0.phase == .gone && read.contains($0.number) } }
    }

    /// Stores all that wait by the time the store is free, in one hold of it: the next pass may take it for as long again.
    /// Holds this model until it is done, whatever screen asked is gone by then.
    private func store() {
        lock.lock()
        let isNew = !isAsked
        isAsked = true
        lock.unlock()
        guard isNew else { return }
        writes.perform({ [self] in
            let waiting = takeWaiting()
            return Array(zip(waiting.map(\.number), data.record(waiting.map(\.answer))))
        }, then: { [self] result in
            guard let recorded = try? result.get() else { return }
            update { state in
                if recorded.contains(where: { if case .failure = $0.1 { true } else { false } }) { state.failures += 1 }
                for (number, outcome) in recorded {
                    guard let index = state.kept.firstIndex(where: { $0.number == number }) else { continue }
                    state.kept[index].phase = switch outcome {
                    case .success(.stored), .success(.already): .stored
                    case .success(.gone): .gone
                    case .failure: .failed
                    }
                }
            }
            reload()
        })
    }

    private func takeWaiting() -> [Kept] {
        lock.lock()
        defer { lock.unlock() }
        isAsked = false
        return current.kept.filter { $0.phase == .waiting }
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
        let windows = windows.compactMap { $0() }
        lock.unlock()
        for window in windows { window.take() }
        changed?()
    }
}
