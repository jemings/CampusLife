/// capture/origin: where a Capture came from.
public struct Origin: Sendable, Hashable, Codable {
    public var type: OriginType
    public var uri: String?
    public var app: String?
    public var publisher: String?
    public var distributedBy: String?
    public var distributedAt: Instant?

    public init(
        type: OriginType, uri: String? = nil, app: String? = nil, publisher: String? = nil,
        distributedBy: String? = nil, distributedAt: Instant? = nil
    ) {
        self.type = type
        self.uri = uri
        self.app = app
        self.publisher = publisher
        self.distributedBy = distributedBy
        self.distributedAt = distributedAt
    }

    enum CodingKeys: String, CodingKey {
        case type, uri, app, publisher
        case distributedBy = "distributed_by"
        case distributedAt = "distributed_at"
    }
}

/// capture/timeline: the monotonic-clock timeline of one recording (D15, E15).
public struct Timeline: Sendable, Hashable, Codable {
    public var bootID: String
    public var anchors: [TimelineAnchor]
    public var startUncertaintyMs: Int64?
    public var events: [TimelineEvent]

    enum CodingKeys: String, CodingKey {
        case anchors, events
        case bootID = "boot_id"
        case startUncertaintyMs = "start_uncertainty_ms"
    }
}

/// A wall-clock reading paired with the monotonic clock of the same boot.
public struct TimelineAnchor: Sendable, Hashable, Codable {
    public var wallMs: Int64
    public var monoNs: Int64

    enum CodingKeys: String, CodingKey {
        case wallMs = "wall_ms"
        case monoNs = "mono_ns"
    }
}

public struct TimelineEvent: Sendable, Hashable, Codable {
    public var type: TimelineEventType
    public var monoNs: Int64
    public var mediaPosMs: Int64

    enum CodingKeys: String, CodingKey {
        case type
        case monoNs = "mono_ns"
        case mediaPosMs = "media_pos_ms"
    }
}

public enum TimelineEventType: String, Sendable, Hashable, Codable, CaseIterable {
    case start, pause, resume, stop, interrupted, silenced
    case segmentOpen = "segment_open"
    case segmentClose = "segment_close"
}

public enum CapturedAtPrecision: String, Sendable, Hashable, Codable, CaseIterable {
    case exact, low
}

/// capture/commit: the Capture a client sends in capture.commit, without the Hub's device_id.
public struct CaptureCommit: Sendable, Hashable, Codable {
    public var id: String
    public var createdAt: Instant
    public var origin: Origin
    public var categoryHint: String?
    public var userNote: String?
    public var url: String?
    public var links: [CaptureLink]
    public var attachments: [CommitAttachment]
    public var timeline: Timeline?

    public init(
        id: String, createdAt: Instant, origin: Origin, categoryHint: String? = nil, userNote: String? = nil,
        url: String? = nil, links: [CaptureLink], attachments: [CommitAttachment], timeline: Timeline? = nil
    ) {
        self.id = id
        self.createdAt = createdAt
        self.origin = origin
        self.categoryHint = categoryHint
        self.userNote = userNote
        self.url = url
        self.links = links
        self.attachments = attachments
        self.timeline = timeline
    }

    enum CodingKeys: String, CodingKey {
        case id, origin, url, links, attachments, timeline
        case createdAt = "created_at"
        case categoryHint = "category_hint"
        case userNote = "user_note"
    }
}

/// A course or lecture session the user picked while capturing; the Hub makes the Relations (A5).
public struct CaptureLink: Sendable, Hashable, Codable {
    public var type: CaptureLinkType
    public var to: String

    public init(type: CaptureLinkType, to: String) {
        self.type = type
        self.to = to
    }
}

public enum CaptureLinkType: String, Sendable, Hashable, Codable, CaseIterable {
    case about
}

/// capture/commit_attachment: one Attachment of a capture.commit.
public struct CommitAttachment: Sendable, Hashable, Codable {
    public var id: String
    public var blobSHA256: String
    public var role: AttachmentRole
    public var seq: Int64?
    public var originalFilename: String?
    public var originalFilenameRaw: String?
    public var declaredMime: String?
    public var capturedAt: Instant?
    public var capturedAtPrecision: CapturedAtPrecision?
    public var capturedMonoNs: Int64?
    public var cloudPolicy: CloudPolicy

    public init(
        id: String, blobSHA256: String, role: AttachmentRole, seq: Int64? = nil, originalFilename: String? = nil,
        originalFilenameRaw: String? = nil, declaredMime: String? = nil, capturedAt: Instant? = nil,
        capturedAtPrecision: CapturedAtPrecision? = nil, capturedMonoNs: Int64? = nil, cloudPolicy: CloudPolicy
    ) {
        self.id = id
        self.blobSHA256 = blobSHA256
        self.role = role
        self.seq = seq
        self.originalFilename = originalFilename
        self.originalFilenameRaw = originalFilenameRaw
        self.declaredMime = declaredMime
        self.capturedAt = capturedAt
        self.capturedAtPrecision = capturedAtPrecision
        self.capturedMonoNs = capturedMonoNs
        self.cloudPolicy = cloudPolicy
    }

    enum CodingKeys: String, CodingKey {
        case id, role, seq
        case blobSHA256 = "blob_sha256"
        case originalFilename = "original_filename"
        case originalFilenameRaw = "original_filename_raw"
        case declaredMime = "declared_mime"
        case capturedAt = "captured_at"
        case capturedAtPrecision = "captured_at_precision"
        case capturedMonoNs = "captured_mono_ns"
        case cloudPolicy = "cloud_policy"
    }
}

/// capture/capture: a Capture row of the changes feed.
public struct Capture: Sendable, Hashable, Codable {
    public var id: String
    public var deviceID: String
    public var createdAt: Instant
    public var origin: Origin
    public var categoryHint: String?
    public var userNote: String?
    public var url: String?
    public var timeline: Timeline?
    /// The user's policy for what is traced to the Capture itself; absent, the course default or the global one (D8).
    public var cloudPolicy: CloudPolicy?
    /// How the Hub's jobs about the row stand (#8 decision 13), kept as the Hub sent it.
    public var processingSummary: [String: JSONValue]?

    enum CodingKeys: String, CodingKey {
        case id, origin, url, timeline
        case deviceID = "device_id"
        case createdAt = "created_at"
        case categoryHint = "category_hint"
        case userNote = "user_note"
        case cloudPolicy = "cloud_policy"
        case processingSummary = "processing_summary"
    }
}

/// capture/attachment: an Attachment row of the changes feed.
public struct Attachment: Sendable, Hashable, Codable {
    public var id: String
    public var captureID: String
    public var blobSHA256: String
    public var role: AttachmentRole
    public var seq: Int64?
    public var originalFilename: String?
    public var originalFilenameRaw: String?
    /// What the user calls it (D55), shown in place of `originalFilename`.
    public var title: String?
    public var declaredMime: String?
    public var detectedMime: String?
    public var capturedAt: Instant?
    public var capturedAtPrecision: CapturedAtPrecision?
    public var capturedMonoNs: Int64?
    public var cloudPolicy: CloudPolicy
    public var backedUpAt: Instant?
    /// How the Hub's jobs about the row stand (#8 decision 13), kept as the Hub sent it.
    public var processingSummary: [String: JSONValue]?

    enum CodingKeys: String, CodingKey {
        case id, role, seq, title
        case captureID = "capture_id"
        case blobSHA256 = "blob_sha256"
        case originalFilename = "original_filename"
        case originalFilenameRaw = "original_filename_raw"
        case declaredMime = "declared_mime"
        case detectedMime = "detected_mime"
        case capturedAt = "captured_at"
        case capturedAtPrecision = "captured_at_precision"
        case capturedMonoNs = "captured_mono_ns"
        case cloudPolicy = "cloud_policy"
        case backedUpAt = "backed_up_at"
        case processingSummary = "processing_summary"
    }
}
