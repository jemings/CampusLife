import Foundation
import Wire

/// The user's own notes, `note` Items (#16 PR8 decision 6): listed newest rev first, made with a title and a body, and
/// saved only when the user says so, each save one patch of the keys changed. A fork of an AI note is made on the Hub
/// (#8); here it is edited like any other note.
public struct Notes: Sendable {
    public struct Note: Sendable, Hashable, Identifiable {
        public let id: String
        public let title: String
        public let body: String?
        /// The Hub's rev; nil for a note made here and not yet read back.
        public let rev: Int64?
        /// The evidence the body's [^key] marks cite, shown and never written here.
        public let refs: [Ref]
        public let pending: Bool
    }

    /// One mark's evidence: a Locator this build cannot read shows as an unknown kind, never as nothing.
    public struct Ref: Sendable, Hashable {
        public let key: String
        public let locators: [Locator]
    }

    private let data: UserData

    public init(data: UserData) {
        self.data = data
    }

    /// The notes shown: those made here and not yet read back, the last made first, then the Hub's by rev, newest first.
    public func list() throws -> [Note] {
        let notes = try data.items().filter { $0.kind == .note }.map(Self.note)
        let made = notes.filter { $0.rev == nil }.reversed()
        let read = notes.compactMap { note in note.rev.map { (rev: $0, note: note) } }
            .sorted { ($0.rev, $0.note.id) > ($1.rev, $1.note.id) }
            .map(\.note)
        return Array(made) + read
    }

    /// Makes the note new holds and returns its id; saving the same new note again makes nothing more.
    public func create(_ new: NewNote) throws -> String {
        try data.create(Self.data(title: new.title, body: new.body), id: new.id, mutationID: new.mutationID)
    }

    /// Makes a note and returns its id.
    public func create(title: String, body: String) throws -> String {
        try data.create(Self.data(title: title, body: body))
    }

    /// A note's data: its body with line feeds, an empty one left out.
    private static func data(title: String, body: String) -> ItemData {
        let text = lineEnds(body)
        return ItemData(kind: .note, title: title, body: text.isEmpty ? nil : text, fields: [:])
    }

    /// Sends what the user changed in draft: one patch of those keys, each from what the user saw when the edit began.
    /// Nothing goes when nothing changed.
    public func save(_ draft: NoteDraft) throws {
        let changes = draft.changes
        if changes.isEmpty { return }
        try data.patch(EntityRef(entity: .item, id: draft.id), changes, seen: draft.seen(of: changes))
    }

    static func note(_ item: UserData.ItemView) -> Note {
        var rev: Int64?
        if case .integer(let number)? = item.row["rev"] { rev = number }
        var body: String?
        if case .string(let text)? = item.row["body"] { body = text }
        return Note(id: item.id, title: item.title ?? "", body: body, rev: rev, refs: refs(item.fields["refs"]), pending: item.pending)
    }

    /// The refs of a note's fields, read where they enter: a ref that is not one is left out.
    static func refs(_ json: JSONValue?) -> [Ref] {
        guard case .array(let values)? = json else { return [] }
        return values.compactMap { value in
            guard case .object(let ref) = value, case .string(let key)? = ref["key"], case .array(let locators)? = ref["locators"] else {
                return nil
            }
            return Ref(key: key, locators: locators.map(locator))
        }
    }

    private static func locator(_ json: JSONValue) -> Locator {
        guard case .object(let members) = json else { return .unknown(kind: "", members: [:]) }
        if let read = try? Locator.read(members) { return read }
        if case .string(let kind)? = members["kind"] { return .unknown(kind: kind, members: members) }
        return .unknown(kind: "", members: members)
    }
}

/// A note being written, before it exists: its ids are made with it, so saving it twice makes one note.
public struct NewNote: Sendable, Hashable {
    public let id: String
    public let mutationID: String
    public var title: String
    public var body: String

    public init(title: String = "", body: String = "") {
        id = newID()
        mutationID = newID()
        self.title = title
        self.body = body
    }
}

/// A note as it is being edited: its title and body when the edit began, which a save carries as the from of each key
/// changed (D18), and as they are now.
public struct NoteDraft: Sendable, Hashable {
    public let id: String
    public let seenTitle: String
    public let seenBody: String?
    public var title: String
    public var body: String

    public init(_ note: Notes.Note) {
        id = note.id
        seenTitle = note.title
        seenBody = note.body
        title = note.title
        body = note.body ?? ""
    }

    /// The keys the user changed, each with what it goes out as: the title in NFC, the body with LF line ends in NFC
    /// (E7). A key left as it was is not here, nor any field of the note, so its refs stay as the Hub has them.
    public var changes: [String: JSONValue] {
        var changes: [String: JSONValue] = [:]
        if nfc(title) != nfc(seenTitle) { changes["title"] = .string(nfc(title)) }
        if lineEnds(body) != lineEnds(seenBody ?? "") { changes["body"] = .string(lineEnds(body)) }
        return changes
    }

    public var isChanged: Bool { !changes.isEmpty }

    /// A note keeps a title.
    public var canSave: Bool { isChanged && !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    /// What the user saw of each of keys when the edit began; null for a body the note did not have.
    func seen(of changes: [String: JSONValue]) -> [String: JSONValue] {
        var seen: [String: JSONValue] = [:]
        if changes["title"] != nil { seen["title"] = .string(seenTitle) }
        if changes["body"] != nil { seen["body"] = seenBody.map(JSONValue.string) ?? .null }
        return seen
    }
}

/// Text of an x-text column as the Hub keeps it: LF line ends, NFC (E7).
func lineEnds(_ text: String) -> String {
    nfc(text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n"))
}

extension LocatorWords {
    /// The words the Android app puts around a place (strings.xml locator_*), a kind this build cannot read as "볼 수
    /// 없는 종류".
    public static let korean = LocatorWords(
        page: { "\($0)쪽" },
        partOfPage: "의 일부",
        slide: { "슬라이드 \($0)" },
        shape: { ", 도형 \($0)" },
        paragraph: { "\($0)번째 문단" },
        line: { "\($0)행" },
        lines: { "\($0)–\($1)행" },
        partOfImage: "그림의 일부",
        wholeFile: "파일 전체",
        unknownKind: { "볼 수 없는 종류 (\($0))" }
    )
}
