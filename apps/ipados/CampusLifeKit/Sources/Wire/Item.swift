/// item/item, an Item row of the changes feed. fields stays JSON as the Hub sent it, so members a newer Hub adds
/// survive; typedFields() reads it for the item's kind.
public struct Item: Sendable, Hashable, Codable {
    public var id: String
    public var kind: ItemKind
    public var schemaVersion: Int64
    public var title: String
    public var body: String?
    public var startsAt: DateValue?
    public var dueAt: DateValue?
    public var endsAt: DateValue?
    public var allDay: Bool?
    public var fields: [String: JSONValue]
    public var rev: Int64
    public var deletedAt: Instant?
    public var evidencePurgedAt: Instant?
    /// How the Hub's jobs about the row stand (#8 decision 13), kept as the Hub sent it.
    public var processingSummary: [String: JSONValue]?

    enum CodingKeys: String, CodingKey {
        case id, kind, title, body, fields, rev
        case schemaVersion = "schema_version"
        case startsAt = "starts_at"
        case dueAt = "due_at"
        case endsAt = "ends_at"
        case allDay = "all_day"
        case deletedAt = "deleted_at"
        case evidencePurgedAt = "evidence_purged_at"
        case processingSummary = "processing_summary"
    }

    public func typedFields() throws -> ItemFields {
        try ItemFields.read(kind: kind, fields: fields)
    }
}

/// The data of a create item Mutation: the Item columns a client writes.
public struct ItemData: Sendable, Hashable, Codable {
    public var kind: ItemKind
    public var title: String
    public var body: String?
    public var startsAt: DateValue?
    public var dueAt: DateValue?
    public var endsAt: DateValue?
    public var allDay: Bool?
    public var fields: [String: JSONValue]

    public init(
        kind: ItemKind, title: String, body: String? = nil, startsAt: DateValue? = nil, dueAt: DateValue? = nil,
        endsAt: DateValue? = nil, allDay: Bool? = nil, fields: [String: JSONValue]
    ) {
        self.kind = kind
        self.title = title
        self.body = body
        self.startsAt = startsAt
        self.dueAt = dueAt
        self.endsAt = endsAt
        self.allDay = allDay
        self.fields = fields
    }

    enum CodingKeys: String, CodingKey {
        case kind, title, body, fields
        case startsAt = "starts_at"
        case dueAt = "due_at"
        case endsAt = "ends_at"
        case allDay = "all_day"
    }

    public func typedFields() throws -> ItemFields {
        try ItemFields.read(kind: kind, fields: fields)
    }
}

/// item/fields/<kind>; the fields of a kind this build does not know stay unknown.
public enum ItemFields: Sendable, Hashable {
    case term(TermFields)
    case course(CourseFields)
    case lectureSession(LectureSessionFields)
    case assignment(AssignmentFields)
    case exam(ExamFields)
    case task(TaskFields)
    case note(NoteFields)
    case event(EventFields)
    case announcement(AnnouncementFields)
    case opportunity(OpportunityFields)
    case organization(OrganizationFields)
    case flashcard(FlashcardFields)
    case unknown([String: JSONValue])

    /// The kinds this build reads fields of, one per item/fields/<kind> schema.
    public static let knownKinds: [ItemKind] = [
        .term, .course, .lectureSession, .assignment, .exam, .task, .note, .event, .announcement, .opportunity, .organization,
        .flashcard,
    ]

    /// The field names item/fields/<kind>.json defines for a known kind; none for another.
    public static func names(of kind: ItemKind) -> Set<String> {
        switch kind {
        case ItemKind.term: ["year", "semester", "starts_on", "ends_on"]
        case ItemKind.course: ["term_id", "instructor", "room", "credits", "schedule_slots", "default_cloud_policy", "confirm_each_send"]
        case ItemKind.lectureSession: ["course_id", "date"]
        case ItemKind.assignment: ["course_id", "due_text", "submission", "progress", "priority", "reminders"]
        case ItemKind.exam: ["course_id", "scope_text", "priority", "reminders"]
        case ItemKind.task: ["progress", "priority", "reminders"]
        case ItemKind.note: ["forked_from_artifact", "input_artifacts", "refs"]
        case ItemKind.event: ["category", "place_text", "organization_id", "url", "reminders"]
        case ItemKind.announcement: ["category", "organization_id", "url", "reminders"]
        case ItemKind.opportunity:
            ["category", "eligibility_text", "due_text", "organization_id", "url", "documents_text", "progress", "priority", "reminders"]
        case ItemKind.organization: ["category", "url"]
        case ItemKind.flashcard: ["course_id", "forked_from_artifact", "forked_from_block", "refs", "mcq"]
        default: []
        }
    }

    public static func read(kind: ItemKind, fields: [String: JSONValue]) throws -> ItemFields {
        let json = JSONValue.object(fields)
        switch kind {
        case ItemKind.term: return .term(try json.decoded(as: TermFields.self))
        case ItemKind.course: return .course(try json.decoded(as: CourseFields.self))
        case ItemKind.lectureSession: return .lectureSession(try json.decoded(as: LectureSessionFields.self))
        case ItemKind.assignment: return .assignment(try json.decoded(as: AssignmentFields.self))
        case ItemKind.exam: return .exam(try json.decoded(as: ExamFields.self))
        case ItemKind.task: return .task(try json.decoded(as: TaskFields.self))
        case ItemKind.note: return .note(try json.decoded(as: NoteFields.self))
        case ItemKind.event: return .event(try json.decoded(as: EventFields.self))
        case ItemKind.announcement: return .announcement(try json.decoded(as: AnnouncementFields.self))
        case ItemKind.opportunity: return .opportunity(try json.decoded(as: OpportunityFields.self))
        case ItemKind.organization: return .organization(try json.decoded(as: OrganizationFields.self))
        case ItemKind.flashcard: return .flashcard(try json.decoded(as: FlashcardFields.self))
        default: return .unknown(fields)
        }
    }

    public func json() throws -> [String: JSONValue] {
        switch self {
        case .term(let fields): return try JSONValue.members(of: fields)
        case .course(let fields): return try JSONValue.members(of: fields)
        case .lectureSession(let fields): return try JSONValue.members(of: fields)
        case .assignment(let fields): return try JSONValue.members(of: fields)
        case .exam(let fields): return try JSONValue.members(of: fields)
        case .task(let fields): return try JSONValue.members(of: fields)
        case .note(let fields): return try JSONValue.members(of: fields)
        case .event(let fields): return try JSONValue.members(of: fields)
        case .announcement(let fields): return try JSONValue.members(of: fields)
        case .opportunity(let fields): return try JSONValue.members(of: fields)
        case .organization(let fields): return try JSONValue.members(of: fields)
        case .flashcard(let fields): return try JSONValue.members(of: fields)
        case .unknown(let fields): return fields
        }
    }
}

public struct TermFields: Sendable, Hashable, Codable {
    public var year: Int64
    public var semester: Semester
    public var startsOn: LocalDay
    public var endsOn: LocalDay

    enum CodingKeys: String, CodingKey {
        case year, semester
        case startsOn = "starts_on"
        case endsOn = "ends_on"
    }
}

public enum Semester: String, Sendable, Hashable, Codable, CaseIterable {
    case first, summer, second, winter
}

public struct CourseFields: Sendable, Hashable, Codable {
    public var termID: String?
    public var instructor: String?
    public var room: String?
    public var credits: Double?
    public var scheduleSlots: [LocalTimeRule]?
    public var defaultCloudPolicy: CloudPolicy?
    public var confirmEachSend: Bool?

    enum CodingKeys: String, CodingKey {
        case instructor, room, credits
        case termID = "term_id"
        case scheduleSlots = "schedule_slots"
        case defaultCloudPolicy = "default_cloud_policy"
        case confirmEachSend = "confirm_each_send"
    }
}

public struct LectureSessionFields: Sendable, Hashable, Codable {
    public var courseID: String
    public var date: LocalDay

    enum CodingKeys: String, CodingKey {
        case date
        case courseID = "course_id"
    }
}

public struct AssignmentFields: Sendable, Hashable, Codable {
    public var courseID: String
    public var dueText: String?
    public var submission: String?
    public var progress: ItemProgress?
    public var priority: Priority?
    public var reminders: [Instant]?

    enum CodingKeys: String, CodingKey {
        case submission, progress, priority, reminders
        case courseID = "course_id"
        case dueText = "due_text"
    }
}

public struct ExamFields: Sendable, Hashable, Codable {
    public var courseID: String
    public var scopeText: String?
    public var priority: Priority?
    public var reminders: [Instant]?

    enum CodingKeys: String, CodingKey {
        case priority, reminders
        case courseID = "course_id"
        case scopeText = "scope_text"
    }
}

public struct TaskFields: Sendable, Hashable, Codable {
    public var progress: ItemProgress
    public var priority: Priority?
    public var reminders: [Instant]?
}

/// common/progress: a task's state, and an assignment's or an application's when the user tracks it (#10 decision 5).
public enum ItemProgress: String, Sendable, Hashable, Codable, CaseIterable {
    case inbox, planned
    case inProgress = "in_progress"
    case blocked, completed, cancelled
}

/// common/priority; an Item without one is of normal priority (#10 decision 4).
public enum Priority: String, Sendable, Hashable, Codable, CaseIterable {
    case high, low
}

public struct NoteFields: Sendable, Hashable, Codable {
    public var forkedFromArtifact: String?
    /// The Artifacts a saved answer was written from, cited in refs or not (#226).
    public var inputArtifacts: [String]?
    /// The evidence the body's `[^key]` marks cite (#8 decision 5), kept as JSON: the app does not read Locators yet.
    public var refs: [JSONValue]?

    enum CodingKeys: String, CodingKey {
        case refs
        case forkedFromArtifact = "forked_from_artifact"
        case inputArtifacts = "input_artifacts"
    }
}

/// The category of event, announcement, opportunity and organization is an open name (#9 decision 8), so a String.
public struct EventFields: Sendable, Hashable, Codable {
    public var category: String?
    public var placeText: String?
    public var organizationID: String?
    public var url: String?
    public var reminders: [Instant]?

    enum CodingKeys: String, CodingKey {
        case category, url, reminders
        case placeText = "place_text"
        case organizationID = "organization_id"
    }
}

public struct AnnouncementFields: Sendable, Hashable, Codable {
    public var category: String?
    public var organizationID: String?
    public var url: String?
    public var reminders: [Instant]?

    enum CodingKeys: String, CodingKey {
        case category, url, reminders
        case organizationID = "organization_id"
    }
}

public struct OpportunityFields: Sendable, Hashable, Codable {
    public var category: String?
    public var eligibilityText: String?
    public var dueText: String?
    public var organizationID: String?
    public var url: String?
    public var documentsText: String?
    public var progress: ItemProgress?
    public var priority: Priority?
    public var reminders: [Instant]?

    enum CodingKeys: String, CodingKey {
        case category, url, progress, priority, reminders
        case eligibilityText = "eligibility_text"
        case dueText = "due_text"
        case organizationID = "organization_id"
        case documentsText = "documents_text"
    }
}

public struct OrganizationFields: Sendable, Hashable, Codable {
    public var category: String?
    public var url: String?
}

/// A card to recall (#66): the Item's title is its front and its body the explanation.
public struct FlashcardFields: Sendable, Hashable, Codable {
    public var courseID: String?
    public var forkedFromArtifact: String?
    /// The block of that note the card was made of (#236).
    public var forkedFromBlock: String?
    /// The evidence the card rests on, kept as JSON like a note's.
    public var refs: [JSONValue]?
    /// Absent on a card that asks a question without claiming an answer.
    public var mcq: Mcq?

    enum CodingKeys: String, CodingKey {
        case refs, mcq
        case courseID = "course_id"
        case forkedFromArtifact = "forked_from_artifact"
        case forkedFromBlock = "forked_from_block"
    }
}

/// A multiple-choice card's choices and the index of the right one, one value a patch replaces whole.
public struct Mcq: Sendable, Hashable, Codable {
    public var choices: [String]
    public var answer: Int64
}
