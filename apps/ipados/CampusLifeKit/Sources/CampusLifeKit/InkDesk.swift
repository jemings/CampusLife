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
}

/// What the canvases of the whole app hand their handwriting to (#17 decision 10). One window at a time has the pen. Each
/// time the pen is lifted the page is saved to the disk at once, off the main thread, and what changed while a save ran is
/// one save after it. It goes to the Hub once the pen has rested, or the page is left: the Hub keeps each version it is
/// sent for good. What a save could not write stays here, and is what the page shows when it is opened again, until it is
/// written or the user drops it.
///
/// Ink is what a canvas hands over, as PencilKit has it: this knows nothing of it.
public final class InkDesk<Ink: Sendable>: @unchecked Sendable {
    public typealias Save = @Sendable (Ink, InkPage, Handwriting.Canvas?) throws -> Handwriting.Canvas?

    /// How long the pen rests before what it wrote is sent.
    public static var rest: TimeInterval { 5 }

    /// Called as what troubles tells of may have changed, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private struct Entry {
        var canvas: Handwriting.Canvas?
        var latest: Ink?
        var trouble: InkTrouble?
    }

    private let save: Save
    private let send: @Sendable () -> Void
    private let run: @Sendable (@escaping @Sendable () -> Void) -> Void
    private let after: @Sendable (TimeInterval, @escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    private var pages: [InkPage: Entry] = [:]
    /// The pages with something to save, in the order it came.
    private var waiting: [InkPage] = []
    private var isSaving = false
    private var settled: [@Sendable () -> Void] = []
    /// Moves on with each save, so only the last one's rest sends.
    private var saves = 0
    private var owesSend = false
    private var holder: (window: UUID, putDown: () -> Bool)?

    /// save: Handwriting.save with sends false; send: Handwriting.send. run starts work off the caller's thread, and after
    /// does once the time is over.
    public init(
        save: @escaping Save, send: @escaping @Sendable () -> Void, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void,
        after: @escaping @Sendable (TimeInterval, @escaping @Sendable () -> Void) -> Void
    ) {
        self.save = save
        self.send = send
        self.run = run
        self.after = after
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

    /// What was written on page and is not on the disk yet: a canvas opened on the page starts with it.
    public func unsaved(on page: InkPage) -> Ink? {
        lock.lock()
        defer { lock.unlock() }
        return pages[page]?.latest
    }

    /// A canvas opens on page and goes on from canvas. Nothing changes when the page has what is not saved yet.
    public func open(_ page: InkPage, from canvas: Handwriting.Canvas?) {
        lock.lock()
        defer { lock.unlock() }
        if pages[page]?.latest == nil { pages[page] = Entry(canvas: canvas) }
    }

    /// The pen was lifted: all the canvas of page holds now. A page no canvas was opened on takes nothing.
    public func keep(_ ink: Ink, on page: InkPage) {
        lock.lock()
        defer { lock.unlock() }
        guard pages[page] != nil else { return }
        pages[page]?.latest = ink
        want(page)
    }

    /// A canvas is gone, as the page was turned or the document closed: what it wrote is sent without a rest.
    public func leave() {
        lock.lock()
        defer { lock.unlock() }
        sendSoon()
    }

    /// Sends what was written, once the saves that run are done, as the app goes to the background; done is called then.
    public func settle(_ done: @escaping @Sendable () -> Void) {
        lock.lock()
        defer { lock.unlock() }
        for page in pages.keys where pages[page]?.trouble != nil { want(page) }
        sendSoon()
        if isSaving { settled.append(done) } else { done() }
    }

    // MARK: what could not be saved

    /// The pages of the PDF target, or of any, whose handwriting is only in memory because a save failed.
    public func troubles(of target: String? = nil) -> [UnsavedInk] {
        lock.lock()
        defer { lock.unlock() }
        return pages.compactMap { page, entry in entry.trouble.flatMap { target == nil || page.target == target ? UnsavedInk(page: page, trouble: $0) : nil } }
            .sorted { ($0.page.target, $0.page.number) < ($1.page.target, $1.page.number) }
    }

    /// Tries again to save what could not be.
    public func again() {
        lock.lock()
        defer { lock.unlock() }
        for page in pages.keys.sorted(by: { $0.number < $1.number }) where pages[page]?.trouble != nil { want(page) }
    }

    /// The user lets go of what could not be saved of the pages asked about.
    public func drop(_ asked: [UnsavedInk]) {
        lock.lock()
        for page in asked.map(\.page) where pages[page]?.trouble != nil {
            pages[page]?.latest = nil
            pages[page]?.trouble = nil
            waiting.removeAll { $0 == page }
        }
        let changed = changed
        lock.unlock()
        changed?()
    }

    // MARK: saving

    private func want(_ page: InkPage) {
        if !waiting.contains(page) { waiting.append(page) }
        if isSaving { return }
        isSaving = true
        run { [self] in saveAll() }
    }

    private func next() -> (InkPage, Ink, Handwriting.Canvas?)? {
        lock.lock()
        defer { lock.unlock() }
        while !waiting.isEmpty {
            let page = waiting.removeFirst()
            if let entry = pages[page], let ink = entry.latest { return (page, ink, entry.canvas) }
        }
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
            // Something newer came: it is waiting already, and holds this too.
            let isLast = !waiting.contains(page)
            switch result {
            case .success(let canvas):
                pages[page]?.canvas = canvas
                pages[page]?.trouble = nil
                if isLast { pages[page]?.latest = nil }
                saved()
            case .failure(let error):
                if pages[page]?.latest != nil {
                    pages[page]?.trouble = error is Strokes.TooLarge ? .tooLarge : .notWritten("\(error)")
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
