// Open values are ^[a-z][a-z_]*$ strings the Hub may extend (HARNESS.md). A value this build does not know
// decodes and is kept as it came; the constants are the contract's known values.

/// item/item kind. A kind this build does not know keeps its title, dates and body (E21).
public struct ItemKind: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let term = ItemKind(rawValue: "term")
    public static let course = ItemKind(rawValue: "course")
    public static let lectureSession = ItemKind(rawValue: "lecture_session")
    public static let assignment = ItemKind(rawValue: "assignment")
    public static let exam = ItemKind(rawValue: "exam")
    public static let task = ItemKind(rawValue: "task")
    public static let note = ItemKind(rawValue: "note")
    public static let event = ItemKind(rawValue: "event")
    public static let announcement = ItemKind(rawValue: "announcement")
    public static let opportunity = ItemKind(rawValue: "opportunity")
    public static let organization = ItemKind(rawValue: "organization")
    public static let flashcard = ItemKind(rawValue: "flashcard")
}

/// Attachment role; a client sends only the known ones.
public struct AttachmentRole: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let audioSegment = AttachmentRole(rawValue: "audio_segment")
    public static let photo = AttachmentRole(rawValue: "photo")
    public static let file = AttachmentRole(rawValue: "file")
    public static let webSnapshot = AttachmentRole(rawValue: "web_snapshot")
    public static let text = AttachmentRole(rawValue: "text")
}

/// Capture origin type; a client sends only the known ones.
public struct OriginType: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let record = OriginType(rawValue: "record")
    public static let camera = OriginType(rawValue: "camera")
    public static let share = OriginType(rawValue: "share")
    public static let `import` = OriginType(rawValue: "import")
    public static let manual = OriginType(rawValue: "manual")
}

/// Relation type; a client sends only the known ones.
public struct RelationType: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let about = RelationType(rawValue: "about")
    public static let supersedes = RelationType(rawValue: "supersedes")
    public static let renditionOf = RelationType(rawValue: "rendition_of")
    public static let evidence = RelationType(rawValue: "evidence")
    public static let tagged = RelationType(rawValue: "tagged")
    public static let conflictsWith = RelationType(rawValue: "conflicts_with")
}

/// The entity of a changes row; the app skips a row of an entity it does not know.
public struct EntityName: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let capture = EntityName(rawValue: "capture")
    public static let attachment = EntityName(rawValue: "attachment")
    public static let item = EntityName(rawValue: "item")
    public static let relation = EntityName(rawValue: "relation")
    public static let tag = EntityName(rawValue: "tag")
    public static let artifact = EntityName(rawValue: "artifact")
    public static let suggestion = EntityName(rawValue: "suggestion")
    public static let conflictRecord = EntityName(rawValue: "conflict_record")
    public static let recall = EntityName(rawValue: "recall")
    public static let annotationLayer = EntityName(rawValue: "annotation_layer")
}

/// What a stroke was drawn with; a renderer draws one it does not know as pen.
public struct Ink: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let pen = Ink(rawValue: "pen")
    public static let pencil = Ink(rawValue: "pencil")
    public static let marker = Ink(rawValue: "marker")
}

/// common/error code; a code this build does not know is a plain failure.
public struct ErrorCode: RawRepresentable, Sendable, Hashable, Codable {
    public let rawValue: String

    public init(rawValue: String) {
        self.rawValue = rawValue
    }

    public static let invalidRequest = ErrorCode(rawValue: "invalid_request")
    public static let notCanonical = ErrorCode(rawValue: "not_canonical")
    public static let idReuse = ErrorCode(rawValue: "id_reuse")
    public static let hashMismatch = ErrorCode(rawValue: "hash_mismatch")
    public static let chunkMismatch = ErrorCode(rawValue: "chunk_mismatch")
    public static let incomplete = ErrorCode(rawValue: "incomplete")
    public static let unauthorized = ErrorCode(rawValue: "unauthorized")
    public static let deviceRevoked = ErrorCode(rawValue: "device_revoked")
    public static let deviceDormant = ErrorCode(rawValue: "device_dormant")
    public static let notFound = ErrorCode(rawValue: "not_found")
    public static let contractTooOld = ErrorCode(rawValue: "contract_too_old")
    public static let hubStorageFull = ErrorCode(rawValue: "hub_storage_full")
    public static let internalError = ErrorCode(rawValue: "internal_error")
    public static let epochChanged = ErrorCode(rawValue: "epoch_changed")
}
