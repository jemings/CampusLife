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

    /// A file Attachment, when its Capture was made, what it opens, and the lecture sessions it is about, the latest first.
    public struct Entry: Sendable, Hashable, Identifiable {
        public let attachment: Attachment
        public let createdAt: Instant?
        public let material: Material
        public let sessions: [Session]

        public var id: String { attachment.id }

        /// The latest session the file is about.
        public var session: Session? { sessions.first }

        /// The Blob a view of this file opens: the original PDF or the current rendition; nil when it opens nothing.
        public var viewedBlob: String? {
            switch material {
            case .original(let blob), .rendition(_, let blob): blob
            case .noRendition, .unsupported, .identifying: nil
            }
        }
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

        /// The entry of attachmentID a scene had open under course; under another course or unfiled when it moved.
        public func entry(_ attachmentID: String, under course: String?) -> Entry? {
            let all = courses.flatMap(\.entries) + unfiled
            return courses.first { $0.id == course }?.entries.first { $0.id == attachmentID }
                ?? all.first { $0.id == attachmentID }
        }
    }

    /// What the cache knows of a Blob: the name of the file it is or was made from, and its media type.
    public struct Named: Sendable, Hashable {
        public let name: String?
        public let mediaType: String?
    }

    /// The cache rows the shelf is read from.
    public static let entities: [String] = ["attachment", "capture", "artifact", "item", "relation", "annotation_layer"]

    /// The file Attachments of rows, each with what Material.of opens for it from the cached Artifacts, once under every
    /// course a Relation ties it, its Capture or its Blob to, directly or through a lecture session of that course;
    /// those tied to no course are unfiled, once. An entry carries the sessions of its course and those whose course is
    /// not cached, so a lecture detail finds the files about its session whether or not its course is cached. Courses go
    /// by title; within one, the latest session first, a file about none last, then the newest Capture, a Capture not
    /// cached last. A row this build cannot read is left out.
    public static func of(_ rows: [CachedRow]) -> Shelf {
        let read = Rows(rows)
        var filed: [String: [Entry]] = [:]
        var unfiled: [Entry] = []
        for attachment in read.attachments where attachment.role == .file {
            let places = read.places(of: attachment)
            let createdAt = read.captures[attachment.captureID]?.createdAt
            let material = materialOf(attachment, read.artifacts, read.layers)
            if places.courses.isEmpty {
                unfiled.append(Entry(attachment: attachment, createdAt: createdAt, material: material, sessions: latestFirst(places.courseless)))
            }
            for (course, sessions) in places.courses {
                let entry = Entry(
                    attachment: attachment, createdAt: createdAt, material: material,
                    sessions: latestFirst(sessions + places.courseless)
                )
                filed[course, default: []].append(entry)
            }
        }
        let courses = filed.compactMap { id, entries -> Course? in
            guard let course = read.items[id] else { return nil }
            let term = stringField(course, "term_id").flatMap { read.items[$0]?.title }
            return Course(id: id, title: course.title, term: term, entries: entries.sorted(by: newestFirst))
        }
        return Shelf(
            courses: courses.sorted { ($0.title, $0.id) < ($1.title, $1.id) },
            unfiled: unfiled.sorted(by: newestFirst)
        )
    }

    /// What the cache knows of the Blob sha256 a citation names: a file's own Blob as that Attachment names and types it;
    /// an Artifact's content as its type says (a rendition is a PDF), named after the Attachment whose Blob it was made
    /// from.
    public static func named(_ sha256: String, in rows: [CachedRow]) -> Named {
        let read = Rows(rows)
        if let attachment = read.attachment(of: sha256) {
            return Named(name: attachment.originalFilename, mediaType: attachment.detectedMime ?? attachment.declaredMime)
        }
        guard let artifact = read.artifacts.first(where: { string($0["content_blob"]) == sha256 }) else {
            return Named(name: nil, mediaType: nil)
        }
        let type = string(artifact["artifact_type"]) == "rendition" ? Material.pdf : nil
        let from = string(artifact["subject_ref"]).flatMap { $0.hasPrefix("blob:") ? String($0.dropFirst("blob:".count)) : nil }
        return Named(name: from.flatMap { read.attachment(of: $0)?.originalFilename }, mediaType: type)
    }

    /// Whether rows, a feed read to its end, still have what session opens: the Attachment of a file on the shelf and the Blob
    /// of it that is open, or the very Blob a citation names, whatever newer one there is. A row this build cannot read has
    /// every Blob its text names.
    static func holds(_ session: MaterialsModel.Session, in rows: [CachedRow]) -> Bool {
        if case .shelved(let entry) = session.subject,
           !rows.contains(where: { $0.entity == "attachment" && $0.id == entry.id }) { return false }
        let blob = MaterialsModel.blob(of: session)
        return rows.contains { row in
            guard row.data.contains(blob) else { return false }
            let data = Data(row.data.utf8)
            switch row.entity {
            case "attachment":
                return (try? WireJSON.decode(Attachment.self, from: data)).map { $0.blobSHA256 == blob } ?? true
            case "artifact":
                return (try? WireJSON.decode([String: JSONValue].self, from: data)).map { string($0["content_blob"]) == blob } ?? true
            default:
                return false
            }
        }
    }

    /// The content Blob of the current extraction of blob: the text of that file, block by block.
    public static func extraction(of blob: String, in rows: [CachedRow]) -> String? {
        let current = currentArtifact(Rows(rows).artifacts, subjectRef: "blob:\(blob)", artifactType: "extraction")
        return current.flatMap { string($0["content_blob"]) }
    }

    /// The recording Capture captureID holds: its timeline and the Blobs of its audio segments cached, by seq; a
    /// segment without a seq has no place on it. Of two with one seq the one with the greatest id is the recording's, as
    /// the Hub's evidence._on_segment reads them in id order into one per seq.
    public static func recording(_ captureID: String, in rows: [CachedRow]) -> Recording? {
        let read = Rows(rows)
        guard let capture = read.captures[captureID] else { return nil }
        var segments: [Int64: String] = [:]
        for attachment in read.attachments.sorted(by: { $0.id < $1.id })
        where attachment.captureID == captureID && attachment.role == .audioSegment {
            if let seq = attachment.seq { segments[seq] = attachment.blobSHA256 }
        }
        return Recording(timeline: capture.timeline, segments: segments)
    }

    /// A current rendition this build cannot read counts as none: what the Attachment's type gives without one. A Blob
    /// name that is not a sha256 opens nothing: it would name a path, not a copy.
    private static func materialOf(
        _ attachment: Attachment, _ artifacts: [[String: JSONValue]], _ layers: [AnnotationLayer]
    ) -> Material {
        let material = (try? Material.of(attachment, artifacts: artifacts, layers: layers))
            ?? ((try? Material.of(attachment, artifacts: [], layers: [])) ?? .unsupported)
        switch material {
        case .original(let blob) where !isSHA256(blob): return .unsupported
        case .rendition(_, let blob) where !isSHA256(blob): return .noRendition
        default: return material
        }
    }

    private static func latestFirst(_ sessions: [Session]) -> [Session] {
        sessions.sorted { one, other in
            switch (one.date, other.date) {
            case (let a?, let b?) where a != b: return a > b
            case (.some, nil): return true
            case (nil, .some): return false
            default: return one.id < other.id
            }
        }
    }

    private static func newestFirst(_ one: Entry, _ other: Entry) -> Bool {
        let oneDate = one.session?.date ?? ""
        let otherDate = other.session?.date ?? ""
        if oneDate != otherDate { return oneDate > otherDate }
        switch (one.createdAt, other.createdAt) {
        case (let a?, let b?) where a != b: return a.millisecondsSinceEpoch > b.millisecondsSinceEpoch
        case (.some, nil): return true
        case (nil, .some): return false
        default: return one.attachment.id < other.attachment.id
        }
    }

    private static func string(_ value: JSONValue?) -> String? {
        if case .string(let text)? = value { return text }
        return nil
    }

    private static func stringField(_ item: Item, _ name: String) -> String? {
        string(item.fields[name])
    }

    /// The rows read once, each kind as the shelf uses it.
    private struct Rows {
        var attachments: [Attachment] = []
        var captures: [String: Capture] = [:]
        var artifacts: [[String: JSONValue]] = []
        var items: [String: Item] = [:]
        var relations: [Relation] = []
        var layers: [AnnotationLayer] = []

        init(_ rows: [CachedRow]) {
            for row in rows {
                let data = Data(row.data.utf8)
                switch row.entity {
                case "attachment":
                    if let attachment = try? WireJSON.decode(Attachment.self, from: data) { attachments.append(attachment) }
                case "capture":
                    if let capture = try? WireJSON.decode(Capture.self, from: data) { captures[capture.id] = capture }
                case "artifact":
                    if let artifact = try? WireJSON.decode([String: JSONValue].self, from: data) { artifacts.append(artifact) }
                case "item":
                    if let item = try? WireJSON.decode(Item.self, from: data), item.deletedAt == nil { items[item.id] = item }
                case "relation":
                    if let relation = try? WireJSON.decode(Relation.self, from: data) { relations.append(relation) }
                case "annotation_layer":
                    if let layer = try? WireJSON.decode(AnnotationLayer.self, from: data) { layers.append(layer) }
                default:
                    break
                }
            }
        }

        /// A cached Attachment of the Blob sha256, one with a name first.
        func attachment(of sha256: String) -> Attachment? {
            let of = attachments.filter { $0.blobSHA256 == sha256 }
            return of.first { $0.originalFilename != nil } ?? of.first
        }

        /// What attachment is about: each course, with its lecture sessions the attachment is about, and the lecture
        /// sessions whose course is not cached.
        func places(of attachment: Attachment) -> (courses: [String: [Session]], courseless: [Session]) {
            let ends: Set<String> = [
                "attachment:\(attachment.id)", "capture:\(attachment.captureID)", "blob:\(attachment.blobSHA256)",
            ]
            var courses: [String: [String: Session]] = [:]
            var courseless: [String: Session] = [:]
            for relation in relations {
                let other: String
                if ends.contains(relation.from) {
                    other = relation.to
                } else if ends.contains(relation.to) {
                    other = relation.from
                } else {
                    continue
                }
                guard other.hasPrefix("item:"), let item = items[String(other.dropFirst("item:".count))] else { continue }
                switch item.kind.rawValue {
                case "course":
                    if courses[item.id] == nil { courses[item.id] = [:] }
                case "lecture_session":
                    let session = Session(id: item.id, title: item.title, date: Lectures.date(of: item))
                    if let course = MaterialShelf.stringField(item, "course_id"), items[course] != nil {
                        courses[course, default: [:]][session.id] = session
                    } else {
                        courseless[session.id] = session
                    }
                default:
                    break
                }
            }
            return (courses.mapValues { Array($0.values) }, Array(courseless.values))
        }
    }
}
