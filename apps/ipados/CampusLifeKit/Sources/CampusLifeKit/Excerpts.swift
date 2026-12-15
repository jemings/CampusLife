import Foundation
import Wire

/// What an Inbox card shows of a web snapshot's text.
public enum Excerpt: Sendable, Hashable {
    /// Nothing to show: the snapshot is not extracted yet, or its body is not an extraction's text.
    case nothing
    /// The body is on its way.
    case coming
    /// text, cut when the text went on past Excerpts.chars; missed when no block of the body is the doc_path asked
    /// for, and text is the head in its place.
    case shown(text: String, cut: Bool, missed: Bool)
    /// The body did not come, for the reason.
    case unavailable(MaterialFiles.Reason)
    /// A large body over a metered network, bytes still to come: it comes only on the user's yes.
    case large(bytes: Int64)
}

/// A web snapshot's text as an Inbox card cites it (#76 PR3 decisions 1 and 2, as Android's data/Excerpts.kt). The text
/// is the body of the current extraction Artifact of the snapshot Blob, as Review puts it on the card (Extraction); the
/// body comes only through open, which is MaterialFiles.open and checks the sha256, and a large Blob only with the
/// user's yes. A doc_path shows the block whose ref is that doc_path, else the head, said to be one; a web_snapshot
/// shows the head, its anchor not being a place the extracted text keeps. At most ExtractionText.readBytes of the body
/// are read and at most chars characters shown. What an ask showed is kept, so it is read once, not each time its card
/// is drawn, until the copies are cleared: clears counts the clears (HubCopies.clears).
public final class Excerpts: @unchecked Sendable {
    /// The extraction Artifact id whose content Blob body is a snapshot's text.
    public struct Extraction: Sendable, Hashable {
        public var id: String
        public var body: String

        public init(id: String, body: String) {
            self.id = id
            self.body = body
        }
    }

    /// The excerpt of the snapshot Blob snapshot from its extraction: the block at names, or the head when at is nil or
    /// names none. It is the key of what is kept, so a newer extraction is asked anew.
    public struct Ask: Sendable, Hashable {
        public var snapshot: String
        public var extraction: Extraction
        /// A doc_path Locator, or nil for the head.
        public var at: Locator?

        public init(snapshot: String, extraction: Extraction, at: Locator?) {
            self.snapshot = snapshot
            self.extraction = extraction
            self.at = at
        }
    }

    public typealias Open = @Sendable (_ sha256: String, _ large: Bool, _ progress: (MaterialFiles.Opened) -> Void) throws -> MaterialFiles.Opened

    /// The UTF-16 units an excerpt shows at most, as Android counts its characters.
    public static let chars = 500
    /// The asks whose excerpts are kept.
    public static let kept = 256

    /// What an ask showed, read before the clears-th clear.
    private struct Read {
        let excerpt: Excerpt
        let clears: Int64
    }

    private let open: Open
    private let clears: @Sendable () -> Int64
    private let lock = NSLock()
    /// The asks read lately, the most lately used last.
    private var known: [Ask: Read] = [:]
    private var order: [Ask] = []

    public init(open: @escaping Open, clears: @escaping @Sendable () -> Int64) {
        self.open = open
        self.clears = clears
    }

    /// What ask showed when it was last read, so a card drawn again shows it at once; nil when it was not read.
    public func kept(_ ask: Ask) -> Excerpt? {
        lock.lock()
        defer { lock.unlock() }
        guard let read = known[ask] else { return nil }
        guard read.clears == clears() else {
            known[ask] = nil
            order.removeAll { $0 == ask }
            return nil
        }
        order.removeAll { $0 == ask }
        order.append(ask)
        return read.excerpt
    }

    /// Reads the body once: an ask kept shows what it showed. A copy gone before it was read is fetched again once, as
    /// MaterialFiles' ready says, then told as cleared. Only what the body says is kept, not why it did not come. Runs on
    /// the caller's thread; progress hears coming while the body is on its way.
    public func of(_ ask: Ask, large: Bool = false, progress: (Excerpt) -> Void = { _ in }) throws -> Excerpt {
        if let kept = kept(ask) { return kept }
        let clearsBefore = clears()
        var fetchedAgain = false
        while true {
            let opened = try open(ask.extraction.body, large) { step in
                if case .progress = step { progress(.coming) }
            }
            switch opened {
            case .progress: return .coming
            case .unavailable(let reason): return .unavailable(reason)
            case .large(let bytes): return .large(bytes: bytes)
            case .ready(let file):
                if FileManager.default.fileExists(atPath: file.path), let excerpt = try? Self.read(file, at: ask.at) {
                    keep(ask, Read(excerpt: excerpt, clears: clearsBefore))
                    return excerpt
                }
                if fetchedAgain { return .unavailable(.cleared) }
                fetchedAgain = true
            }
        }
    }

    private func keep(_ ask: Ask, _ read: Read) {
        lock.lock()
        defer { lock.unlock() }
        known[ask] = read
        order.removeAll { $0 == ask }
        order.append(ask)
        while order.count > Self.kept + 1 {
            known[order.removeFirst()] = nil
        }
    }

    /// The Blob a Locator that may rest on a web page names: a web_snapshot's, or a doc_path's (citations.py).
    public static func pageOf(_ locator: Locator) -> String? {
        switch locator {
        case .webSnapshot(let blob, _, _), .docPath(let blob, _, _): blob
        default: nil
        }
    }

    /// The excerpt locator has (#76 PR3 decision 2): a web_snapshot's head, or a doc_path's block when its Blob is a web
    /// snapshot among snapshots; no other kind or document has one, nor a snapshot without an extraction among
    /// extractions, by the Blob it is of.
    public static func ask(_ locator: Locator, snapshots: [String: Snapshot], extractions: [String: Extraction]) -> Ask? {
        guard let blob = pageOf(locator) else { return nil }
        if case .docPath = locator, snapshots[blob] == nil { return nil }
        guard let extraction = extractions[blob] else { return nil }
        if case .docPath = locator { return Ask(snapshot: blob, extraction: extraction, at: locator) }
        return Ask(snapshot: blob, extraction: extraction, at: nil)
    }

    /// An extraction body as an excerpt: the text of the block whose refs hold at, or the head, the blocks' texts joined
    /// by a line feed. A body that is not one, or whose bytes are not UTF-8, shows none; one cut short shows the head
    /// read so far.
    static func read(_ file: URL, at: Locator?) throws -> Excerpt {
        guard let text = try ExtractionText.read(file) else { return .nothing }
        if let at, let cited = text.blocks.first(where: { $0.docPaths.contains(at) }) {
            return shown(cited.text, missed: false)
        }
        let head = text.blocks.map(\.text).joined(separator: "\n")
        return head.isEmpty ? .nothing : shown(head, missed: at != nil)
    }

    /// text up to chars UTF-16 units, cut where a grapheme ends.
    static func shown(_ text: String, missed: Bool) -> Excerpt {
        guard text.utf16.count > chars else { return .shown(text: text, cut: false, missed: missed) }
        var end = text.startIndex
        var units = 0
        for index in text.unicodeScalars.indices {
            let next = text.unicodeScalars.index(after: index)
            let width = text.utf16.distance(from: index, to: next)
            if units + width > chars { break }
            units += width
            end = next
        }
        return .shown(text: String(text.unicodeScalars[..<end]), cut: true, missed: missed)
    }
}
