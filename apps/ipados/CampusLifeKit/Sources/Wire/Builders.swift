// The models a client writes: what it builds itself, rather than reads from the Hub.

extension Origin {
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
}

extension CaptureLink {
    public init(type: CaptureLinkType, to: String) {
        self.type = type
        self.to = to
    }
}

extension CaptureCommit {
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
}

extension CommitAttachment {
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
}

extension ItemData {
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
}

extension CommitCapture {
    public init(mutationID: String, capture: CaptureCommit) {
        self.mutationID = mutationID
        self.capture = capture
    }
}

extension CreateItem {
    public init(mutationID: String, id: String, data: ItemData) {
        self.mutationID = mutationID
        self.id = id
        self.data = data
    }
}

extension Patch {
    public init(mutationID: String, entity: MutableEntity, id: String, set: [String: SetEntry]) {
        self.mutationID = mutationID
        self.entity = entity
        self.id = id
        self.set = set
    }
}

extension Delete {
    public init(mutationID: String, entity: MutableEntity, id: String) {
        self.mutationID = mutationID
        self.entity = entity
        self.id = id
    }
}

extension Restore {
    public init(mutationID: String, entity: MutableEntity, id: String) {
        self.mutationID = mutationID
        self.entity = entity
        self.id = id
    }
}

extension SetEntry {
    public init(seen: Seen, to: JSONValue) {
        self.seen = seen
        self.to = to
    }
}

/// The x-text columns of each entity: a patch sends the from_hash of their text, not the text (E11).
public let textColumns: [MutableEntity: Set<String>] = [.item: ["body"]]

extension MutationResult {
    public init(
        mutationID: String, result: MutationOutcome, reason: RejectReason? = nil, appliedFields: [String]? = nil,
        conflictedFields: [String]? = nil, conflictRecordIDs: [String]? = nil, missingBlobs: [String]? = nil,
        original: FirstResult? = nil
    ) {
        self.mutationID = mutationID
        self.result = result
        self.reason = reason
        self.appliedFields = appliedFields
        self.conflictedFields = conflictedFields
        self.conflictRecordIDs = conflictRecordIDs
        self.missingBlobs = missingBlobs
        self.original = original
    }
}

extension FirstResult {
    public init(
        mutationID: String, result: MutationOutcome, reason: RejectReason? = nil, appliedFields: [String]? = nil,
        conflictedFields: [String]? = nil, conflictRecordIDs: [String]? = nil
    ) {
        self.mutationID = mutationID
        self.result = result
        self.reason = reason
        self.appliedFields = appliedFields
        self.conflictedFields = conflictedFields
        self.conflictRecordIDs = conflictRecordIDs
    }
}

extension ChangesPage {
    public init(hubID: String, epoch: String, changes: [Change], nextSince: Int64, hasMore: Bool) {
        self.hubID = hubID
        self.epoch = epoch
        self.changes = changes
        self.nextSince = nextSince
        self.hasMore = hasMore
    }
}

extension Change {
    public init(entity: EntityName, id: String, rev: Int64, deleted: Bool, data: [String: JSONValue]? = nil) {
        self.entity = entity
        self.id = id
        self.rev = rev
        self.deleted = deleted
        self.data = data
    }
}
