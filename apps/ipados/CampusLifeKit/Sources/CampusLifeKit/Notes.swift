import Foundation
import Wire

/// The user's own notes, `note` Items (#16 PR8 decision 6).
public struct Notes: Sendable {
    public struct Note: Sendable, Hashable, Identifiable {
        public let id: String
        public let title: String
        public let body: String?
        public let rev: Int64?
        public let refs: [Ref]
        public let pending: Bool
    }

    public struct Ref: Sendable, Hashable {
        public let key: String
        public let locators: [Locator]
    }

    public init(data: UserData) {}

    public func list() throws -> [Note] {
        throw StoreError.refused("not built")
    }

    public func create(title: String, body: String) throws -> String {
        throw StoreError.refused("not built")
    }

    public func save(_ draft: NoteDraft) throws {
        throw StoreError.refused("not built")
    }
}

/// A note as it is being edited.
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

    public var changes: [String: JSONValue] { [:] }

    public var isChanged: Bool { false }

    public var canSave: Bool { false }
}

extension LocatorWords {
    public static let korean = LocatorWords(
        page: { _ in "" }, partOfPage: "", slide: { _ in "" }, shape: { _ in "" }, paragraph: { _ in "" }, line: { _ in "" },
        lines: { _, _ in "" }, partOfImage: "", wholeFile: "", unknownKind: { _ in "" }
    )
}
