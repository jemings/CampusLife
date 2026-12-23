import Foundation
import Wire

private struct ResolveVector: Decodable {
    let explicit: CloudPolicy?
    let courseDefault: CloudPolicy?
    let globalDefault: CloudPolicy
    let expected: CloudPolicy

    enum CodingKeys: String, CodingKey {
        case explicit, expected
        case courseDefault = "course_default"
        case globalDefault = "global_default"
    }
}

private struct MinVector: Decodable {
    let policies: [CloudPolicy]
    let expected: CloudPolicy
}

private struct TextHashVector: Decodable {
    let text: String
    let hash: String
}

private struct TimeRuleVector: Decodable {
    let rule: LocalTimeRule
    let occurrences: [Occurrence]
}

private struct CurrentVector: Decodable {
    let artifacts: [[String: JSONValue]]
    let subjectRef: String
    let artifactType: String
    let expected: String?

    enum CodingKeys: String, CodingKey {
        case artifacts, expected
        case subjectRef = "subject_ref"
        case artifactType = "artifact_type"
    }
}

private struct SegmentStartsVector: Decodable {
    let timeline: Timeline
    let segments: Int64
    let expected: [Int64]?
}

private struct PositionVector: Decodable {
    let timeline: Timeline
    let monoNs: Int64
    let expected: Int64?

    enum CodingKeys: String, CodingKey {
        case timeline, expected
        case monoNs = "mono_ns"
    }
}

private struct CaptureMsVector: Decodable {
    let timeline: Timeline
    let segments: Int64
    let seq: Int64
    let localMs: Int64
    let expected: Int64?

    enum CodingKeys: String, CodingKey {
        case timeline, segments, seq, expected
        case localMs = "local_ms"
    }
}

private struct LocatorTextVector: Decodable {
    let locator: [String: JSONValue]
    let text: String
}

private struct InboxVector: Decodable {
    let rows: [CachedEntity]
    let suggestions: [String]
    let captures: [String]
}

private struct MaterialVector: Decodable {
    let attachment: Attachment
    let artifacts: [[String: JSONValue]]
    let layers: [AnnotationLayer]
    let expected: [String: JSONValue]
}

private struct RenderedTypesVector: Decodable {
    let types: [String]
}

private struct WindowVector: Decodable {
    let first: CalendarDate
    let last: CalendarDate
}

/// An agenda entry as the agenda vectors write it: its last day only when its date has an end.
private struct EntryVector: Decodable, Equatable {
    let id: String
    let role: String
    let first: CalendarDate
    let last: CalendarDate?

    init(_ entry: Agenda.Entry) {
        id = entry.item.id
        role = entry.role.rawValue
        first = entry.days.first
        last = entry.end == nil ? nil : entry.days.last
    }
}

private struct EntriesVector: Decodable {
    let items: [Item]
    let window: WindowVector
    let entries: [EntryVector]
}

private struct LateVector: Decodable {
    let dueAt: DateValue?
    let reminders: [Instant]
    let late: [Instant]

    enum CodingKeys: String, CodingKey {
        case reminders, late
        case dueAt = "due_at"
    }
}

private struct DoneVector: Decodable {
    let progress: [ItemProgress]
}

private struct MovedVector: Decodable {
    let reminders: [Instant]
    let from: DateValue
    let to: DateValue
    let moved: [Instant]?
}

private struct ScheduleVector: Decodable, Equatable {
    let ease: Int64
    let reps: Int64
    let lapses: Int64
    let interval: Int64
    let nextOn: CalendarDate?

    enum CodingKeys: String, CodingKey {
        case ease, reps, lapses, interval
        case nextOn = "next_on"
    }

    init(_ schedule: Srs.Schedule) {
        ease = schedule.ease
        reps = schedule.reps
        lapses = schedule.lapses
        interval = schedule.interval
        nextOn = schedule.nextOn
    }
}

private struct SrsVector: Decodable {
    let recalls: [Recall]
    let expected: ScheduleVector?
}

private struct CardsVector: Decodable {
    struct Expected: Codable {
        let data: [String: JSONValue]
        let made: [String]
    }

    let artifactID: String
    let courseID: String?
    let blocks: [[String: JSONValue]]
    let cards: [[String: JSONValue]]
    let expected: Expected

    enum CodingKeys: String, CodingKey {
        case blocks, cards, expected
        case artifactID = "artifact_id"
        case courseID = "course_id"
    }

    func outcome() throws -> Expected {
        var data: [String: JSONValue] = [:]
        for block in blocks {
            guard let id = identifier(block), let made = NoteCards.data(of: block, artifactID: artifactID, courseID: courseID) else { continue }
            data[id] = try JSONValue(encoding: made)
        }
        return Expected(data: data, made: NoteCards.made(of: blocks, artifactID: artifactID, cards: cards))
    }
}

/// A Material as the material vectors write it: its name, and the Blob it opens when it opens one.
private func vectorMembers(_ material: Material) -> [String: JSONValue] {
    switch material {
    case .original(let blob): ["material": .string("original"), "blob": .string(blob)]
    case .rendition(_, let blob): ["material": .string("rendition"), "blob": .string(blob)]
    case .noRendition: ["material": .string("no_rendition")]
    case .unsupported: ["material": .string("unsupported")]
    case .identifying: ["material": .string("identifying")]
    }
}

/// The words of the Hub's review page, which the locator_text vectors hold (#64 decision 6).
let hubWords = LocatorWords(
    page: { "p.\($0)" },
    partOfPage: ", part of the page",
    slide: { "slide \($0)" },
    shape: { ", shape \($0)" },
    paragraph: { "¶\($0)" },
    line: { "L\($0)" },
    lines: { "L\($0)–\($1)" },
    partOfImage: "part of the image",
    wholeFile: "the whole file",
    unknownKind: { "a place of kind \($0) this Hub cannot show" }
)

/// Text compared code point by code point; Swift's String == takes canonically equivalent texts as equal.
private struct CodePoints: Equatable, CustomStringConvertible {
    let text: String

    var description: String { text }

    static func == (lhs: CodePoints, rhs: CodePoints) -> Bool {
        lhs.text.unicodeScalars.elementsEqual(rhs.text.unicodeScalars)
    }
}

extension CodePoints {
    /// The JSON of value, its members in one order.
    init(json value: some Encodable) throws {
        self.init(text: String(decoding: try WireJSON.encode(value), as: UTF8.self))
    }
}

private func identifier(_ row: [String: JSONValue]) -> String? {
    if case .string(let id)? = row["id"] { return id }
    return nil
}

/// One check per vector file; a check gives nil when the Swift function agrees with the vector.
func vectorChecks(fixtureRoot root: URL) -> [() -> String?] {
    var all: [() -> String?] = []
    all += checks(root, "policy/resolve", ResolveVector.self) { vector in
        (CloudPolicy.resolve(explicit: vector.explicit, courseDefault: vector.courseDefault, globalDefault: vector.globalDefault), vector.expected)
    }
    all += checks(root, "policy/min", MinVector.self) { vector in
        (try CloudPolicy.effective(vector.policies), vector.expected)
    }
    all += checks(root, "text_hash", TextHashVector.self) { vector in
        (textHash(vector.text), vector.hash)
    }
    all += checks(root, "time_rule/expand", TimeRuleVector.self) { vector in
        (try vector.rule.occurrences(), vector.occurrences)
    }
    all += checks(root, "current/pick", CurrentVector.self) { (vector) -> (actual: JSONValue?, expected: JSONValue?) in
        let picked = currentArtifact(vector.artifacts, subjectRef: vector.subjectRef, artifactType: vector.artifactType)
        return (picked?["id"], vector.expected.map(JSONValue.string))
    }
    all += checks(root, "timeline/segment_starts", SegmentStartsVector.self) { vector in
        (vector.timeline.segmentStarts(segments: vector.segments), vector.expected)
    }
    all += checks(root, "timeline/position", PositionVector.self) { vector in
        (vector.timeline.position(atMonoNs: vector.monoNs), vector.expected)
    }
    all += checks(root, "timeline/capture_ms", CaptureMsVector.self) { vector in
        (vector.timeline.captureMs(segments: vector.segments, seq: vector.seq, localMs: vector.localMs), vector.expected)
    }
    all += checks(root, "locator_text", LocatorTextVector.self) { vector in
        (CodePoints(text: try Locator.read(vector.locator).text(hubWords)), CodePoints(text: vector.text))
    }
    all += checks(root, "inbox", InboxVector.self) { (vector) -> (actual: [[String?]], expected: [[String?]]) in
        let inbox = try Inbox(rows: vector.rows)
        let actual = [inbox.suggestions.map(identifier), inbox.captures.map { Optional($0.id) }]
        let expected = [vector.suggestions.map { Optional($0) }, vector.captures.map { Optional($0) }]
        return (actual, expected)
    }
    all += checks(root, "material", MaterialVector.self) { vector in
        (vectorMembers(try Material.of(vector.attachment, artifacts: vector.artifacts, layers: vector.layers)), vector.expected)
    }
    all += checks(root, "rendered_media_types", RenderedTypesVector.self) { vector in
        (Material.renderedMediaTypes, Set(vector.types))
    }
    all += checks(root, "agenda/entries", EntriesVector.self) { (vector) -> (actual: [EntryVector], expected: [EntryVector]) in
        let window = try DateRange(first: vector.window.first, last: vector.window.last)
        return (try Agenda.entries(vector.items, window: window).map(EntryVector.init), vector.entries)
    }
    all += checks(root, "reminders/late", LateVector.self) { vector in
        (try Reminders.late(dueAt: vector.dueAt, reminders: vector.reminders), vector.late)
    }
    all += checks(root, "reminders/moved", MovedVector.self) { vector in
        (try Reminders.moved(vector.reminders, from: vector.from, to: vector.to), vector.moved)
    }
    all += checks(root, "done", DoneVector.self) { vector in
        (Agenda.done, Set(vector.progress))
    }
    all += checks(root, "srs/schedule", SrsVector.self) { vector in
        (try Srs.schedule(vector.recalls).map(ScheduleVector.init), vector.expected)
    }
    all += checks(root, "cards", CardsVector.self) { vector in
        (try CodePoints(json: vector.outcome()), try CodePoints(json: vector.expected))
    }
    return all
}

private func checks<Vector: Decodable, Value: Equatable>(
    _ root: URL,
    _ directory: String,
    _ vector: Vector.Type,
    compute: @escaping (Vector) throws -> (actual: Value, expected: Value)
) -> [() -> String?] {
    let base = root.appending(path: directory, directoryHint: .isDirectory)
    return jsonFiles(under: base).map { relative in
        let check: () -> String? = {
            let name = "\(directory)/\(relative)"
            do {
                let (actual, expected) = try compute(WireJSON.decode(Vector.self, from: Data(contentsOf: base.appending(path: relative))))
                return actual == expected ? nil : "\(name): gives \(actual), the vector expects \(expected)"
            } catch {
                return "\(name): \(error)"
            }
        }
        return check
    }
}
