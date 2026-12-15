import Foundation
import Wire

/// The lecture sessions the cache holds, by course, and what "강의 상세" shows of one (#16 PR8d decisions 1, 6, 9 and
/// 11): its AI note (the current lecture_note, by Wire currentArtifact), the notes before it, the user's notes forked
/// from them, the files and the recordings about it, and how the Hub's note jobs stand.
public enum Lectures {
    public static let entities = MaterialShelf.entities

    public struct Session: Sendable, Hashable, Identifiable {
        public let id: String
        public let title: String
        /// The calendar date of fields.date (YYYY-MM-DD); nil when the row gives none this build reads.
        public let date: String?
        public let courseID: String?
    }

    public struct CourseSessions: Sendable, Hashable, Identifiable {
        /// The course's id; empty for the sessions whose course is not cached.
        public let id: String
        /// The course's title; nil for the sessions whose course is not cached.
        public let title: String?
        public let sessions: [Session]
    }

    /// One lecture_note Artifact of a session.
    public struct NoteVersion: Sendable, Hashable, Identifiable {
        public let id: String
        /// The content Blob, the body.
        public let body: String
        public let createdAt: Instant?
    }

    /// A note Item the user forked from one of the session's notes.
    public struct Fork: Sendable, Hashable, Identifiable {
        public let id: String
        public let title: String
    }

    /// An audio segment about the session.
    public struct Segment: Sendable, Hashable, Identifiable {
        /// The Attachment's id.
        public let id: String
        public let capture: String
        public let seq: Int64?
        public let blob: String
        public let mediaType: String?
    }

    public struct Detail: Sendable, Hashable {
        public let session: Session
        public let course: String?
        /// The current lecture_note; nil when the Hub has none cached here.
        public let current: NoteVersion?
        /// The other lecture_notes of the session, newest first.
        public let previous: [NoteVersion]
        public let status: NoteStatus
        public let forks: [Fork]
        /// The shelf's files about the session.
        public let materials: [MaterialShelf.Entry]
        /// The recordings' segments, by Capture as made, each in seq order.
        public let recordings: [Segment]
    }

    /// A note forked from a session's lecture_note: that session, and whether it has a current note newer than the one
    /// forked ("새 버전 있음").
    public struct ForkOf: Sendable, Hashable {
        public let session: String
        public let newer: Bool
    }

    public static func of(_ rows: [CachedRow]) -> [CourseSessions] { [] }

    public static func detail(_ sessionID: String, in rows: [CachedRow]) -> Detail? { nil }

    public static func forks(_ rows: [CachedRow]) -> [String: ForkOf] { [:] }

    public static func transcript(of blob: String, in rows: [CachedRow]) -> String? { nil }
}
