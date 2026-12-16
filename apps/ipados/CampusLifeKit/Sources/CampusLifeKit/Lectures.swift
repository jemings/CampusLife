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

    /// The sessions of rows by course, a deleted one left out: courses by title, the sessions whose course is not cached
    /// last; within one, the latest date first, a session without one last.
    public static func of(_ rows: [CachedRow]) -> [CourseSessions] {
        let read = Read(rows)
        var byCourse: [String: [Session]] = [:]
        for item in read.items.values where item.kind.rawValue == "lecture_session" {
            let session = sessionOf(item)
            let course = session.courseID.flatMap { read.items[$0] }.map(\.id) ?? ""
            byCourse[course, default: []].append(session)
        }
        let courses = byCourse.map { id, sessions in
            CourseSessions(id: id, title: id.isEmpty ? nil : read.items[id]?.title, sessions: sessions.sorted(by: latestFirst))
        }
        return courses.sorted { one, other in
            switch (one.title, other.title) {
            case (let a?, let b?): (a, one.id) < (b, other.id)
            case (.some, nil): true
            case (nil, _): false
            }
        }
    }

    /// What "강의 상세" shows of sessionID; nil when the cache holds no such session, or it was deleted.
    public static func detail(_ sessionID: String, in rows: [CachedRow]) -> Detail? {
        let read = Read(rows)
        guard let item = read.items[sessionID], item.kind.rawValue == "lecture_session" else { return nil }
        let session = sessionOf(item)
        let notes = read.artifacts.filter { string($0["subject_ref"]) == "item:\(sessionID)" && string($0["artifact_type"]) == "lecture_note" }
        let current = currentArtifact(notes, subjectRef: "item:\(sessionID)", artifactType: "lecture_note").flatMap(version)
        let previous = notes.compactMap(version).filter { $0.id != current?.id }.sorted { one, other in
            (one.createdAt?.millisecondsSinceEpoch ?? 0, one.id) > (other.createdAt?.millisecondsSinceEpoch ?? 0, other.id)
        }
        let noteIDs = Set(notes.compactMap { string($0["id"]) })
        let forks = read.items.values
            .filter { $0.kind == .note && string($0.fields["forked_from_artifact"]).map { noteIDs.contains($0) } == true }
            .sorted { ($0.rev, $0.id) > ($1.rev, $1.id) }
            .map { Fork(id: $0.id, title: $0.title) }
        let shelf = MaterialShelf.of(rows)
        let materials = (shelf.courses.flatMap(\.entries) + shelf.unfiled).filter { $0.sessions.contains { session in session.id == sessionID } }
        var seen: Set<String> = []
        return Detail(
            session: session, course: session.courseID.flatMap { read.items[$0]?.title }, current: current, previous: previous,
            status: NoteStatus.of(item.processingSummary, hasNote: current != nil), forks: forks,
            materials: materials, recordings: read.segments(about: sessionID)
        )
    }

    /// The notes of rows forked from a lecture_note it holds, by note id.
    public static func forks(_ rows: [CachedRow]) -> [String: ForkOf] {
        let read = Read(rows)
        var byID: [String: [String: JSONValue]] = [:]
        for artifact in read.artifacts where string(artifact["artifact_type"]) == "lecture_note" {
            if let id = string(artifact["id"]) { byID[id] = artifact }
        }
        var found: [String: ForkOf] = [:]
        for note in read.items.values where note.kind == .note {
            guard let from = string(note.fields["forked_from_artifact"]), let artifact = byID[from],
                  let subject = string(artifact["subject_ref"]), subject.hasPrefix("item:")
            else { continue }
            let current = currentArtifact(read.artifacts, subjectRef: subject, artifactType: "lecture_note")
            found[note.id] = ForkOf(session: String(subject.dropFirst("item:".count)), newer: string(current?["id"]) != from)
        }
        return found
    }

    /// The content Blob of the current transcript of the audio segment blob.
    public static func transcript(of blob: String, in rows: [CachedRow]) -> String? {
        let current = currentArtifact(Read(rows).artifacts, subjectRef: "blob:\(blob)", artifactType: "transcript")
        return string(current?["content_blob"])
    }

    /// The calendar date of a lecture session's local_date field; nil when the field is not that object.
    static func date(of item: Item) -> String? {
        if case .string(let text)? = item.fields["date"] { return text }
        if case .object(let local)? = item.fields["date"] { return string(local["date"]) }
        return nil
    }

    private static func sessionOf(_ item: Item) -> Session {
        Session(id: item.id, title: item.title, date: date(of: item), courseID: string(item.fields["course_id"]))
    }

    private static func version(_ artifact: [String: JSONValue]) -> NoteVersion? {
        guard let id = string(artifact["id"]), let body = string(artifact["content_blob"]) else { return nil }
        return NoteVersion(id: id, body: body, createdAt: string(artifact["created_at"]).flatMap { try? Instant(parsing: $0) })
    }

    private static func latestFirst(_ one: Session, _ other: Session) -> Bool {
        switch (one.date, other.date) {
        case (let a?, let b?) where a != b: return a > b
        case (.some, nil): return true
        case (nil, .some): return false
        default: return (one.title, one.id) < (other.title, other.id)
        }
    }

    static func string(_ value: JSONValue?) -> String? {
        if case .string(let text)? = value { return text }
        return nil
    }

    /// The rows read once, each kind as the lectures use it; a row this build cannot read is left out.
    private struct Read {
        var items: [String: Item] = [:]
        var attachments: [Attachment] = []
        var captures: [String: Capture] = [:]
        var artifacts: [[String: JSONValue]] = []
        var relations: [Relation] = []

        init(_ rows: [CachedRow]) {
            for row in rows {
                let data = Data(row.data.utf8)
                switch row.entity {
                case "item":
                    if let item = try? WireJSON.decode(Item.self, from: data), item.deletedAt == nil { items[item.id] = item }
                case "attachment":
                    if let attachment = try? WireJSON.decode(Attachment.self, from: data) { attachments.append(attachment) }
                case "capture":
                    if let capture = try? WireJSON.decode(Capture.self, from: data) { captures[capture.id] = capture }
                case "artifact":
                    if let artifact = try? WireJSON.decode([String: JSONValue].self, from: data) { artifacts.append(artifact) }
                case "relation":
                    if let relation = try? WireJSON.decode(Relation.self, from: data) { relations.append(relation) }
                default:
                    break
                }
            }
        }

        /// The audio segments about sessionID, linked one by one or by their Capture, as the Hub's session_inputs reads
        /// them: by Capture (created_at, id), each in seq order.
        func segments(about sessionID: String) -> [Segment] {
            var linked: Set<String> = []
            var byCapture: Set<String> = []
            for relation in relations where relation.type == .about && relation.to == "item:\(sessionID)" {
                if relation.from.hasPrefix("attachment:") { linked.insert(String(relation.from.dropFirst("attachment:".count))) }
                if relation.from.hasPrefix("capture:") { byCapture.insert(String(relation.from.dropFirst("capture:".count))) }
            }
            let about = attachments.filter { $0.role == .audioSegment && (linked.contains($0.id) || byCapture.contains($0.captureID)) }
            let ordered = about.sorted { one, other in
                let a = captures[one.captureID]
                let b = captures[other.captureID]
                let aKey = (a?.createdAt.millisecondsSinceEpoch ?? Int64.max, one.captureID, one.seq ?? 0, one.id)
                let bKey = (b?.createdAt.millisecondsSinceEpoch ?? Int64.max, other.captureID, other.seq ?? 0, other.id)
                return aKey < bKey
            }
            var blobs: Set<String> = []
            return ordered.filter { blobs.insert($0.blobSHA256).inserted }.map { attachment in
                Segment(
                    id: attachment.id, capture: attachment.captureID, seq: attachment.seq, blob: attachment.blobSHA256,
                    mediaType: attachment.detectedMime ?? attachment.declaredMime
                )
            }
        }
    }
}
