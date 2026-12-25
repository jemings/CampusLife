import Foundation

/// The handwriting of the pages of one open document that are on the screen (#17 decision 9). Each is read from this
/// device, and the overlays that are not here are fetched, one at a time, for the pages on the screen alone. A layer
/// another Device goes on writing shows as it was until what the Hub drew of it anew is here, so handwriting never blinks
/// away.
public final class InkPages: @unchecked Sendable {
    public typealias Open = @Sendable (_ sha256: String, _ stopped: () -> Bool) throws -> MaterialFiles.Opened

    public struct Drawn: Sendable, Hashable, Identifiable {
        public enum File: Sendable, Hashable {
            case drawing(URL)
            case overlay(URL)
        }

        public let id: String
        /// Names what is drawn, whatever place its file has now.
        public let sha256: String
        public let file: File
    }

    /// Why something of the page is not drawn as it is now.
    public enum Missing: Sendable, Hashable {
        /// The Hub has not drawn it yet, or could not.
        case notDrawn
        case coming
        case unavailable(MaterialFiles.Reason)
    }

    public struct Page: Sendable, Hashable {
        /// In the order they lie, the last on top.
        public var layers: [Drawn] = []
        /// The layer this device goes on in: an open canvas draws it in its place.
        public var own: String?
        public var missing: Missing?
        /// Whether what misses shows as it was before.
        public var showsBefore = false
        /// How many of layers this device can go on in though another wrote them.
        public var others = 0
        public var conflicts = 0
        public var refused = 0
        /// How many of layers this device wrote and could go on in instead of own.
        public var pickable = 0

        public init(
            layers: [Drawn] = [], own: String? = nil, missing: Missing? = nil, showsBefore: Bool = false, others: Int = 0, conflicts: Int = 0,
            refused: Int = 0, pickable: Int = 0
        ) {
            self.layers = layers
            self.own = own
            self.missing = missing
            self.showsBefore = showsBefore
            self.others = others
            self.conflicts = conflicts
            self.refused = refused
            self.pickable = pickable
        }
    }

    /// Called with a page on the screen as it changed, on the thread that changed it.
    public var changed: (@Sendable (_ number: Int64, Page) -> Void)?

    private struct Shown {
        var ink: PageInk
        var before: [String: Drawn] = [:]
    }

    private let target: String
    private let read: @Sendable (InkPage) throws -> PageInk
    private let file: @Sendable (String) -> URL?
    private let open: Open
    private let run: @Sendable (@escaping @Sendable () -> Void) -> Void
    private let lock = NSRecursiveLock()
    /// Held from a read to its telling, so an older read never comes after a newer one. Not held while a file is fetched.
    private let reads = NSRecursiveLock()
    private var shown: [Int64: Shown] = [:]
    private var onScreen: Set<Int64> = []
    private var failed: [String: MaterialFiles.Reason] = [:]
    private var isFetching = false
    private var isClosed = false

    /// The reads and fetches run on run, off the caller's thread, a read beside a fetch. read and file are Handwriting's; open is MaterialFiles.open.
    public init(
        target: String, read: @escaping @Sendable (InkPage) throws -> PageInk, file: @escaping @Sendable (String) -> URL?,
        open: @escaping Open, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void
    ) {
        self.target = target
        self.read = read
        self.file = file
        self.open = open
        self.run = run
    }

    public func appear(_ number: Int64) {
        locked { _ = onScreen.insert(number) }
        run { [self] in readAnew([number]) }
    }

    public func disappear(_ number: Int64) {
        locked { _ = onScreen.remove(number) }
    }

    /// Reads the pages on the screen again, as after a pass or a save. again: the user asks for what did not come too, as a
    /// pass that reached the Hub does.
    public func reload(again: Bool = false) {
        let numbers = locked {
            if again { failed = [:] }
            return onScreen.sorted()
        }
        run { [self] in readAnew(numbers) }
    }

    /// The document was closed: nothing more is fetched or told.
    public func close() {
        locked {
            isClosed = true
            changed = nil
        }
    }

    private func locked<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    private func readAnew(_ numbers: [Int64]) {
        for number in numbers {
            reads.lock()
            defer { reads.unlock() }
            // A read that failed leaves the page as it was; the next pass reads it again.
            guard let ink = try? read(InkPage(target: target, number: number)) else { continue }
            locked {
                shown[number, default: Shown(ink: ink)].ink = ink
                tell(number)
            }
        }
        fetch()
    }

    /// The layers of number as they can be drawn now, kept for when one of them changes.
    private func tell(_ number: Int64) {
        guard var now = shown[number] else { return }
        var page = Page(own: now.ink.own, others: now.ink.others, conflicts: now.ink.conflicts, refused: now.ink.refused, pickable: now.ink.pickable)
        for layer in now.ink.layers {
            var drawn: Drawn?
            var missing: Missing?
            switch layer.look {
            case .drawing(let sha256): drawn = file(sha256).map { Drawn(id: layer.id, sha256: sha256, file: .drawing($0)) }
            case .overlay(let sha256):
                drawn = file(sha256).map { Drawn(id: layer.id, sha256: sha256, file: .overlay($0)) }
                if drawn == nil { missing = failed[sha256].map(Missing.unavailable) ?? .coming }
            case .notDrawn: missing = .notDrawn
            }
            if let drawn {
                now.before[layer.id] = drawn
            } else if let before = now.before[layer.id] {
                page.showsBefore = true
                drawn = before
            }
            if let drawn { page.layers.append(drawn) }
            page.missing = Self.first(page.missing, missing)
        }
        shown[number] = now
        if onScreen.contains(number) { changed?(number, page) }
    }

    /// Of two the one the user can act on, then the one that does not pass by itself.
    private static func first(_ one: Missing?, _ other: Missing?) -> Missing? {
        func rank(_ missing: Missing?) -> Int {
            switch missing {
            case .unavailable: 0
            case .notDrawn: 1
            case .coming: 2
            case nil: 3
            }
        }
        return rank(other) < rank(one) ? other : one
    }

    private func wanted() -> String? {
        onScreen.sorted().lazy.flatMap { self.shown[$0]?.ink.layers ?? [] }.compactMap { layer in
            guard case .overlay(let sha256) = layer.look, self.failed[sha256] == nil, self.file(sha256) == nil else { return nil }
            return sha256
        }.first
    }

    private func fetch() {
        let isMine = locked {
            if isFetching || isClosed { return false }
            isFetching = true
            return true
        }
        guard isMine else { return }
        while true {
            let next = locked { () -> String? in
                let next = isClosed ? nil : wanted()
                if next == nil { isFetching = false }
                return next
            }
            guard let next else { return }
            let opened = try? open(next) { locked { isClosed } }
            locked {
                switch opened {
                case .ready: if file(next) == nil { failed[next] = .cleared }
                case .unavailable(let reason): failed[next] = reason
                case .large, .progress, nil: failed[next] = .offline
                }
                for number in onScreen where shown[number]?.ink.layers.contains(where: { $0.look == .overlay(next) }) == true { tell(number) }
            }
        }
    }
}
