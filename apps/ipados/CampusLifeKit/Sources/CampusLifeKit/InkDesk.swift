import Foundation
import Wire

/// Why what was written on a page is not on the disk yet.
public enum InkTrouble: Sendable, Hashable {
    /// More than a Hub reads of one page: nothing but erasing helps.
    case tooLarge
    case notWritten(String)
}

/// A page whose handwriting is only in memory, as a save of it failed.
public struct UnsavedInk: Sendable, Hashable {
    public let page: InkPage
    public let trouble: InkTrouble
    /// Which lift of the pen it is of: what is written after is another.
    let lift: Int
}

/// Where the canvas that is open on a page goes on; at is nil as long as nothing of it was saved.
public struct OpenCanvas: Sendable, Hashable {
    public let at: Handwriting.Canvas?
}

/// What the canvases of the whole app hand their handwriting to (#17 decision 10). One window at a time has the pen. Each
/// time the pen is lifted the page is saved to the disk at once, off the main thread, and what changed while a save ran is
/// one save after it. It goes to the Hub once the pen has rested, or the page is left: the Hub keeps each version it is
/// sent for good. What a save could not write stays here, and is what the page shows when it is opened again, until it is
/// written or the user drops it.
///
/// Each canvas has a turn at its page, and hands its handwriting over by it. PencilKit may finish a stroke once the canvas
/// was put away and the page is open on another. Such a stroke goes on from where its own canvas was, so the Hub makes it a
/// layer beside the newer one: neither takes the place of the other.
///
/// Ink is what a canvas hands over, as PencilKit has it: this knows nothing of it.
public final class InkDesk<Ink: Sendable>: @unchecked Sendable {
    public typealias Save = @Sendable (Ink, InkPage, Handwriting.Canvas?) throws -> Handwriting.Canvas?

    /// How long the pen rests before what it wrote is sent.
    public static var rest: TimeInterval { 5 }

    /// Called as what troubles tells of may have changed, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    public struct Turn: Sendable, Hashable {
        fileprivate let number: Int
    }

    /// What a canvas starts from is being read. The page counts as written on until this is gone.
    public struct Reading: Sendable {
        fileprivate let page: InkPage
        fileprivate let changes: Int
        fileprivate let writing: any Sendable
    }

    public enum Start: Sendable {
        /// What was written on the page and is not on the disk yet: the canvas goes on from it.
        case unsaved(Ink, Turn)
        case read(Reading)
    }

    private struct Entry {
        let page: InkPage
        var canvas: Handwriting.Canvas?
        var latest: Ink?
        var trouble: InkTrouble?
        var lift = 0
        var isOpen = true
        /// Held while the canvas is open or something of it is not saved.
        var writing: (any Sendable)?
    }

    private let save: Save
    private let send: @Sendable () -> Void
    private let run: @Sendable (@escaping @Sendable () -> Void) -> Void
    private let after: @Sendable (TimeInterval, @escaping @Sendable () -> Void) -> Void
    private let writing: @Sendable (InkPage) -> any Sendable
    private let lock = NSRecursiveLock()
    private var entries: [Turn: Entry] = [:]
    /// The last turn of each page.
    private var newest: [InkPage: Turn] = [:]
    /// Moves on as something of a page is handed over or saved, so that what was read of it before is known to be old.
    private var changes: [InkPage: Int] = [:]
    private var lifts = 0
    /// The turns with something to save, in the order it came.
    private var waiting: [Turn] = []
    private var isSaving = false
    /// Whose save runs. The last has what it saves; those before it handed that on as the page was opened again.
    private var saving: [Turn] = []
    private var settled: [@Sendable () -> Void] = []
    /// Moves on with each save, so only the last one's rest sends.
    private var saves = 0
    private var owesSend = false
    private var holder: (window: UUID, putDown: () -> Bool)?

    /// save: Handwriting.save with sends false; send: Handwriting.send. run starts work off the caller's thread, and after
    /// does once the time is over. writing is Handwriting.write(on:).
    public init(
        save: @escaping Save, send: @escaping @Sendable () -> Void, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void,
        after: @escaping @Sendable (TimeInterval, @escaping @Sendable () -> Void) -> Void,
        writing: @escaping @Sendable (InkPage) -> any Sendable
    ) {
        self.save = save
        self.send = send
        self.run = run
        self.after = after
        self.writing = writing
    }

    // MARK: the pen

    /// Gives window the pen, once the one that has it put it down. putDown hands over what its canvas holds and lets the
    /// canvas go; false while a stroke is being drawn, and then the pen stays where it is.
    public func take(_ window: UUID, putDown: @escaping () -> Bool) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if let holder, holder.window != window, !holder.putDown() { return false }
        holder = (window, putDown)
        return true
    }

    public func release(_ window: UUID) {
        lock.lock()
        defer { lock.unlock() }
        if holder?.window == window { holder = nil }
    }

    // MARK: a page

    /// What was written on page last and is not on the disk yet.
    public func unsaved(on page: InkPage) -> Ink? {
        lock.lock()
        defer { lock.unlock() }
        return newest[page].flatMap { entries[$0]?.latest }
    }

    /// The canvas open on page, in whatever window; nil when none is.
    public func openCanvas(on page: InkPage) -> OpenCanvas? {
        lock.lock()
        defer { lock.unlock() }
        guard let turn = newest[page], let entry = entries[turn], entry.isOpen else { return nil }
        return OpenCanvas(at: entry.canvas)
    }

    /// A canvas is about to open on page. What is not saved yet is its own from now on; otherwise it is read from the disk
    /// (Handwriting.start), and open tells whether that is still the newest.
    public func start(on page: InkPage) -> Start {
        lock.lock()
        defer { lock.unlock() }
        guard let last = newest[page], var entry = entries[last], let ink = entry.latest else {
            return .read(Reading(page: page, changes: changes[page, default: 0], writing: writing(page)))
        }
        entry.isOpen = true
        let turn = turn(entry)
        entries[last]?.latest = nil
        entries[last]?.trouble = nil
        letGo(last)
        if let place = waiting.firstIndex(of: last) { waiting[place] = turn }
        if saving.last == last { saving.append(turn) }
        return .unsaved(ink, turn)
    }

    /// The canvas read since start opens, and goes on from canvas. nil when something of the page was handed over or saved
    /// meanwhile: what was read is not the newest, and is to be read again.
    public func open(_ reading: Reading, from canvas: Handwriting.Canvas?) -> Turn? {
        lock.lock()
        defer { lock.unlock() }
        guard changes[reading.page, default: 0] == reading.changes else { return nil }
        return turn(Entry(page: reading.page, canvas: canvas, writing: reading.writing))
    }

    private func turn(_ entry: Entry) -> Turn {
        let turn = Turn(number: entries.count)
        entries[turn] = entry
        newest[entry.page] = turn
        return turn
    }

    /// The pen was lifted: all the canvas of turn holds now, also once it was put away.
    public func keep(_ ink: Ink, by turn: Turn) {
        lock.lock()
        defer { lock.unlock() }
        guard let page = entries[turn]?.page else { return }
        lifts += 1
        entries[turn]?.latest = ink
        entries[turn]?.lift = lifts
        if entries[turn]?.writing == nil { entries[turn]?.writing = writing(page) }
        changes[page, default: 0] += 1
        want(turn)
    }

    /// The canvas of turn was put away, as the page was turned or the document closed: what it wrote is sent without a rest.
    public func putAway(_ turn: Turn) {
        lock.lock()
        defer { lock.unlock() }
        entries[turn]?.isOpen = false
        letGo(turn)
        sendSoon()
    }

    /// The page counts as written on no more once nothing of turn is open or unsaved.
    private func letGo(_ turn: Turn) {
        if let entry = entries[turn], !entry.isOpen, entry.latest == nil { entries[turn]?.writing = nil }
    }

    /// Sends what was written, once the saves that run are done, as the app goes to the background; done is called then.
    public func settle(_ done: @escaping @Sendable () -> Void) {
        lock.lock()
        defer { lock.unlock() }
        wantTroubled()
        sendSoon()
        if isSaving { settled.append(done) } else { done() }
    }

    // MARK: what could not be saved

    /// The pages of the PDF target, or of any, whose handwriting is only in memory because a save failed.
    public func troubles(of target: String? = nil) -> [UnsavedInk] {
        lock.lock()
        defer { lock.unlock() }
        return entries.values.compactMap { entry in
            guard target == nil || entry.page.target == target else { return nil }
            return entry.trouble.map { UnsavedInk(page: entry.page, trouble: $0, lift: entry.lift) }
        }.sorted { ($0.page.target, $0.page.number, $0.lift) < ($1.page.target, $1.page.number, $1.lift) }
    }

    /// Tries again to save what could not be.
    public func again() {
        lock.lock()
        defer { lock.unlock() }
        wantTroubled()
    }

    private func wantTroubled() {
        for turn in entries.keys.sorted(by: { $0.number < $1.number }) where entries[turn]?.trouble != nil { want(turn) }
    }

    /// The user lets go of what could not be saved, as asked about. What was written on the page after the question holds
    /// that too, and stays: troubles still tells of it.
    public func drop(_ asked: [UnsavedInk]) {
        lock.lock()
        let lifts = Set(asked.map(\.lift))
        for (turn, entry) in entries where entry.trouble != nil && lifts.contains(entry.lift) {
            entries[turn]?.latest = nil
            entries[turn]?.trouble = nil
            waiting.removeAll { $0 == turn }
            letGo(turn)
        }
        let changed = changed
        lock.unlock()
        changed?()
    }

    // MARK: saving

    private func want(_ turn: Turn) {
        if !waiting.contains(turn) { waiting.append(turn) }
        if isSaving { return }
        isSaving = true
        run { [self] in saveAll() }
    }

    private func next() -> (InkPage, Ink, Handwriting.Canvas?)? {
        lock.lock()
        defer { lock.unlock() }
        while !waiting.isEmpty {
            let turn = waiting.removeFirst()
            if let entry = entries[turn], let ink = entry.latest {
                saving = [turn]
                return (entry.page, ink, entry.canvas)
            }
        }
        saving = []
        isSaving = false
        let done = settled
        settled = []
        done.forEach { $0() }
        return nil
    }

    private func saveAll() {
        while let (page, ink, canvas) = next() {
            let result = Result { try save(ink, page, canvas) }
            lock.lock()
            guard let turn = saving.last else { fatalError("a save ended that did not run") }
            switch result {
            case .success(let canvas):
                for turn in saving { entries[turn]?.canvas = canvas }
                entries[turn]?.trouble = nil
                // Otherwise something newer came: it is waiting already, and holds this too.
                if !waiting.contains(turn) { entries[turn]?.latest = nil }
                letGo(turn)
                changes[page, default: 0] += 1
                saved()
            case .failure(let error):
                if entries[turn]?.latest != nil {
                    entries[turn]?.trouble = error is Strokes.TooLarge ? .tooLarge : .notWritten("\(error)")
                }
            }
            let changed = changed
            lock.unlock()
            changed?()
        }
    }

    // MARK: sending

    private func saved() {
        owesSend = true
        saves += 1
        let mine = saves
        after(Self.rest) { [self] in
            lock.lock()
            defer { lock.unlock() }
            if saves == mine && owesSend { sendNow() }
        }
    }

    private func sendSoon() {
        if isSaving { settled.append { [self] in if owesSend { sendNow() } } } else if owesSend { sendNow() }
    }

    private func sendNow() {
        owesSend = false
        run(send)
    }
}
