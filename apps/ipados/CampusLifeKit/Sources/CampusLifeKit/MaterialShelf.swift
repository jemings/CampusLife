import Foundation
import Wire

/// The material the Hub sent, by course (#16 할 일 7).
public struct MaterialShelf {
    /// A lecture session an Attachment is about.
    public struct Session: Sendable, Hashable {
        public let id: String
        public let title: String
        public let date: String?
    }

    /// A file Attachment, when its Capture was made, what it opens, and the session it is about.
    public struct Entry: Sendable, Hashable, Identifiable {
        public let attachment: Attachment
        public let createdAt: Instant?
        public let material: Material
        public let session: Session?

        public var id: String { attachment.id }
    }

    public struct Course: Sendable, Hashable, Identifiable {
        public let id: String
        public let title: String
        public let term: String?
        public let entries: [Entry]
    }

    public struct Shelf: Sendable, Hashable {
        public let courses: [Course]
        public let unfiled: [Entry]

        public static let empty = Shelf(courses: [], unfiled: [])
    }

    /// What the cache knows of a Blob: the name of the file it is or was made from, and its media type.
    public struct Named: Sendable, Hashable {
        public let name: String?
        public let mediaType: String?
    }

    public static func of(_ rows: [CachedRow]) -> Shelf {
        .empty
    }

    public static func named(_ sha256: String, in rows: [CachedRow]) -> Named {
        Named(name: nil, mediaType: nil)
    }

    public static func extraction(of blob: String, in rows: [CachedRow]) -> String? {
        nil
    }

    public static func recording(_ captureID: String, in rows: [CachedRow]) -> Recording? {
        nil
    }
}
