import Foundation
import Wire

/// The write seam for Captures: ids, Blob files and the capture.commit are made in here (Android's
/// data/CaptureOutbox.kt). A sealed Capture's commit waits held until every Blob of it is stored.
public final class CaptureOutbox: @unchecked Sendable {
    /// Hands copy the bytes of a file, open for as long as copy runs.
    public typealias Reader = @Sendable (_ copy: (InputStream) throws -> Void) throws -> Void

    /// A file to copy in: read is called once, as its turn comes.
    public struct Incoming: Sendable {
        public let read: Reader
        public let role: AttachmentRole
        public let filename: String?
        public let declaredMime: String?

        public init(read: @escaping Reader, role: AttachmentRole, filename: String? = nil, declaredMime: String? = nil) {
            self.read = read
            self.role = role
            self.filename = filename
            self.declaredMime = declaredMime
        }

        public static func bytes(_ data: Data, role: AttachmentRole, filename: String? = nil, declaredMime: String? = nil) -> Incoming {
            Incoming(read: { copy in try copy(InputStream(data: data)) }, role: role, filename: filename, declaredMime: declaredMime)
        }
    }

    /// Where a Capture made in one step goes: what it is about, and the policy of its files.
    public struct Placement: Sendable, Hashable {
        public var links: [CaptureLink]
        public var cloudPolicy: CloudPolicy

        public init(links: [CaptureLink] = [], cloudPolicy: CloudPolicy = .localOnly) {
            self.links = links
            self.cloudPolicy = cloudPolicy
        }
    }

    /// The transfer state of a Capture (D1), read from its Blobs and its capture.commit.
    public enum CaptureTransfer: String, Sendable, Hashable {
        case pending
        case uploading
        case retryWait = "retry_wait"
        case committed
        case needsAttention = "needs_attention"
        case previousHub = "previous_hub"
    }

    /// A Capture whose capture.commit the Hub refused, as "버리기" asks about it (#253 decision 4).
    public struct Refused: Sendable, Hashable {
        public let captureID: String
        let refusal: RefusalID
        /// It goes again by itself once the Items it is about are back.
        public let waits: Bool
        /// The sha256 of each original on this iPad that goes with it: a file another Capture holds stays, unless the Hub
        /// purged it there.
        public let originals: Set<String>
        /// Those that handwriting alone holds: each goes as soon as no handwriting on this iPad needs it, and nothing asks then.
        public let inked: Set<String>
        /// It holds a link or a memo of its own, not as a file. This and what follows is for the words alone.
        let hasText: Bool
        /// A file of it here stays, as another Capture holds it.
        let isShared: Bool
        /// How many Relations made here to it are still to go to the Hub.
        let links: Int

        /// Whether the user, asked about before, was told what goes now.
        func isAs(_ before: Refused) -> Bool {
            refusal == before.refusal && waits == before.waits && originals == before.originals && inked == before.inked
        }

        /// What the question says goes. It does not say that the Hub has a copy: the cache is old after a restore.
        public var warning: String {
            let goes = if !originals.isEmpty {
                "이 iPad에 있는 원본도 지워지고, 다른 곳에 사본이 없으면 되찾을 수 없습니다."
            } else if hasText {
                "적어 둔 링크나 메모가 지워집니다."
            } else if !inked.isEmpty {
                "이 기록만 지워집니다."
            } else if isShared {
                "이 기록만 지워집니다. 파일은 다른 기록이 쓰고 있어 남습니다."
            } else {
                "이 기록만 지워집니다. 이 iPad에 원본이 없습니다."
            }
            var lines = ["Hub가 받지 않은 기록입니다. \(goes)"]
            if !inked.isEmpty {
                lines.append("이 iPad의 필기가 쓰는 원본은 그 필기에 필요한 동안만 남습니다. 그 뒤에는 원본도 지워지고, 다른 곳에 사본이 없으면 되찾을 수 없습니다.")
            }
            if links > 0 { lines.append("이 기록에 이어 둔 연결 \(links)개도 보내지 못합니다.") }
            if waits { lines.append(Rejection.unlessDropped) }
            return lines.joined(separator: "\n")
        }
    }

    /// A Capture as the capture screen lists it: where it came from, when, its transfer state, the name of its first
    /// file or its url, how many files it holds, and what "버리기" asks about when the Hub refused it.
    public struct Listed: Sendable, Hashable, Identifiable {
        public let id: String
        public let origin: Origin
        public let createdAt: Instant
        public let transfer: CaptureTransfer
        public let name: String?
        public let files: Int
        public let refused: Refused?

        public init(
            id: String, origin: Origin, createdAt: Instant, transfer: CaptureTransfer, name: String?, files: Int, refused: Refused? = nil
        ) {
            self.id = id
            self.origin = origin
            self.createdAt = createdAt
            self.transfer = transfer
            self.name = name
            self.files = files
            self.refused = refused
        }
    }

    /// How many Captures the capture screen lists (Android's tab_capture).
    public static let recentCount = 50

    /// One file of a Capture; filename is the name as received.
    public struct NewFile: Sendable, Hashable {
        public var role: AttachmentRole
        public var cloudPolicy: CloudPolicy
        public var filename: String?
        public var declaredMime: String?
        public var seq: Int64?
        public var capturedAt: Instant?
        public var capturedAtPrecision: CapturedAtPrecision?
        public var capturedMonoNs: Int64?

        public init(
            role: AttachmentRole, cloudPolicy: CloudPolicy, filename: String? = nil, declaredMime: String? = nil,
            seq: Int64? = nil, capturedAt: Instant? = nil, capturedAtPrecision: CapturedAtPrecision? = nil,
            capturedMonoNs: Int64? = nil
        ) {
            self.role = role
            self.cloudPolicy = cloudPolicy
            self.filename = filename
            self.declaredMime = declaredMime
            self.seq = seq
            self.capturedAt = capturedAt
            self.capturedAtPrecision = capturedAtPrecision
            self.capturedMonoNs = capturedMonoNs
        }
    }

    private static let openSeal = "open"
    private static let sealedSeal = "sealed"

    private let db: StoreDatabase
    private let files: BlobFiles
    private let now: () -> Instant
    private let gate: any StoreGate
    private let wrote: () -> Void

    /// gate: what holds the store between passes; wrote runs after each file added, each seal and each Capture made in
    /// one step, once what a pass sends for it is stored.
    public init(
        db: StoreDatabase, files: BlobFiles, now: @escaping () -> Instant, gate: any StoreGate = Ungated(),
        wrote: @escaping () -> Void = {}
    ) {
        self.db = db
        self.files = files
        self.now = now
        self.gate = gate
        self.wrote = wrote
    }

    /// Makes a sealed Capture of files in one step (#16 PR6 P9). Each file is copied into the Blob store and hashed first,
    /// with the gate free, as a pass may hold it for as long as the Hub takes; then, holding the gate, the copies go in
    /// place and one transaction runs place and writes the Capture, its files and its seal, so a process that dies on
    /// the way leaves no Capture. A record that fails takes back the files it put in place (placed). A Capture with no
    /// file, url or note is refused, as the Hub would refuse it.
    public func capture(
        origin: Origin, files incoming: [Incoming], url: String? = nil, place: () throws -> Placement = { Placement() }
    ) throws -> String {
        var copies: [BlobFiles.Copy] = []
        defer {
            for copy in copies { files.discard(copy) }
        }
        for file in incoming {
            var made: BlobFiles.Copy?
            try file.read { source in made = try files.copyIn(source) }
            guard let made else { throw StoreError.refused("\(file.filename ?? "a file") was not read") }
            copies.append(made)
        }
        let id = try gate.betweenPasses {
            try placed(copies) {
                try db.inTransaction {
                    let placement = try place()
                    let id = try add(origin: origin, links: placement.links, categoryHint: nil, userNote: nil, url: url)
                    for (file, copy) in zip(incoming, copies) {
                        let new = NewFile(
                            role: file.role, cloudPolicy: placement.cloudPolicy, filename: file.filename, declaredMime: file.declaredMime
                        )
                        _ = try keep(id, copy.kept, new)
                    }
                    _ = try queueSeal(id, timeline: nil)
                    return id
                }
            }
        }
        wrote()
        return id
    }

    /// Puts copies in place and runs record, holding the gate. When either fails, each file put there for the first time
    /// whose sha256 no Attachment names goes again. One that was there before stays: another Capture may hold it (D2), or a
    /// database that was lost may have named it (BlobFiles.keepUnnamed). LocalCleanup.sweepUnnamed deletes what nothing
    /// needs after a pass, as it does the files of a process that dies between the two.
    private func placed<T>(_ copies: [BlobFiles.Copy], _ record: () throws -> T) throws -> T {
        let new = Set(copies.map(\.kept.sha256)).filter { !files.has($0) }
        do {
            try files.place(copies)
            return try record()
        } catch {
            files.written.locked {
                guard let waiting = try? files.written.held() else { return }
                for sha256 in new {
                    guard (try? db.attachmentNames(sha256: sha256, waiting: waiting)) == false else { continue }
                    try? files.drop(sha256)
                }
            }
            throw error
        }
    }

    /// The latest limit Captures, newest first.
    public func recent(limit: Int = CaptureOutbox.recentCount) throws -> [Listed] {
        try gate.betweenPasses {
            let waiting = try files.written.targets()
            return try db.recentCaptures(limit: limit).map { try listed($0, waiting: waiting) }
        }
    }

    /// Drops the Capture asked about, whose capture.commit the Hub refused (#16 PR6 P12): its Outbox rows, the Capture and
    /// every Blob no other Capture holds go in one transaction, and the files of those Blobs after it (Android's
    /// LocalCleanup, #136), so no row names a file that is gone. They may be the only originals, so that transaction judges
    /// again whether the Capture is still refused as the user was asked: nothing goes when its commit went again, the Hub
    /// took it, or another original would go. The Relations to it stay for the user. A file whose delete fails stays, named
    /// by nothing, until LocalCleanup.sweepUnnamed deletes it. One that a Capture whose file the Hub purged names too goes with
    /// that one (LocalCleanup.auto).
    public func discardRejected(_ asked: Refused) throws -> Discarded {
        let captureID = asked.captureID
        return try gate.betweenPasses {
            try files.written.locked {
                let (waiting, held) = try (files.written.targets(), files.written.held())
                var unnamed: [String] = []
                let discarded = try db.inTransaction { () throws -> Discarded in
                    guard try db.capture(id: captureID) != nil else { return .gone }
                    guard try refused(captureID, waiting: waiting)?.isAs(asked) == true else { return .changed }
                    for link in try db.linksToGo(to: captureID) { try db.loseTarget(link) }
                    let shas = Set(try db.attachments(captureID: captureID).map(\.sha256))
                    for row in try db.outboxRows(entity: EntityName.capture.rawValue, entityID: captureID) {
                        try db.removeOutbox(seq: row.seq)
                    }
                    try db.removeCapture(id: captureID)
                    for sha256 in shas.sorted() {
                        if try db.attachmentNames(sha256: sha256, waiting: held) { continue }
                        try db.removeBlob(sha256: sha256)
                        unnamed.append(sha256)
                    }
                    return .dropped
                }
                for sha256 in unnamed {
                    try? files.drop(sha256)
                }
                return discarded
            }
        }
    }

    /// Writes an open Capture; returns its id.
    public func open(
        origin: Origin, links: [CaptureLink] = [], categoryHint: String? = nil, userNote: String? = nil,
        url: String? = nil
    ) throws -> String {
        try gate.betweenPasses {
            try add(origin: origin, links: links, categoryHint: categoryHint, userNote: userNote, url: url)
        }
    }

    /// Copies source into the Blob store and adds it to the open Capture; returns the Attachment id. The copy is made
    /// with the gate free.
    public func addFile(captureID: String, source: InputStream, file: NewFile) throws -> String {
        guard try isOpen(captureID: captureID) else { throw StoreError.refused("capture \(captureID) is not open") }
        let copy = try files.copyIn(source)
        defer { files.discard(copy) }
        let id = try gate.betweenPasses {
            try placed([copy]) {
                try db.inTransaction {
                    try requireOpen(captureID)
                    return try keep(captureID, copy.kept, file)
                }
            }
        }
        wrote()
        return id
    }

    /// Seals the Capture; its capture.commit goes out once every Blob is stored. Sealing again does nothing. A Capture
    /// with no file, url or note is refused, as the Hub would refuse it: discard it instead.
    public func seal(captureID: String, timeline: Timeline? = nil) throws {
        let queued = try gate.betweenPasses {
            try db.inTransaction { try queueSeal(captureID, timeline: timeline) }
        }
        if queued { wrote() }
    }

    /// Drops an open Capture that holds no file, such as a recording that died as it began.
    public func discard(captureID: String) throws {
        try gate.betweenPasses {
            try db.inTransaction {
                try requireOpen(captureID)
                guard try db.attachmentCount(captureID: captureID) == 0 else {
                    throw StoreError.refused("capture \(captureID) holds files")
                }
                try db.removeCapture(id: captureID)
            }
        }
    }

    /// Whether the Capture is there and still takes files.
    public func isOpen(captureID: String) throws -> Bool {
        try gate.betweenPasses { try db.capture(id: captureID)?.seal == Self.openSeal }
    }

    /// Holding the transaction when there is one: writes an open Capture; returns its id.
    private func add(origin: Origin, links: [CaptureLink], categoryHint: String?, userNote: String?, url: String?) throws -> String {
        let itemReference = #/item:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#
        for link in links where link.to.wholeMatch(of: itemReference) == nil {
            throw StoreError.refused("a link names an item, not \(link.to)")
        }
        let draft = CaptureCommit(
            id: newID(), createdAt: now(), origin: origin, categoryHint: categoryHint, userNote: userNote, url: url,
            links: links, attachments: []
        )
        let text = try jsonText(try JSONValue(encoding: draft).canonical())
        try db.addCapture(LocalCapture(id: draft.id, seal: Self.openSeal, draft: text))
        return draft.id
    }

    /// Holding the transaction; false when the Capture was sealed already.
    private func queueSeal(_ captureID: String, timeline: Timeline?) throws -> Bool {
        guard let capture = try db.capture(id: captureID) else {
            throw StoreError.refused("no capture \(captureID)")
        }
        if capture.seal == Self.sealedSeal { return false }
        var commit = try jsonValue(CaptureCommit.self, from: capture.draft)
        let attachments = try db.attachments(captureID: captureID).map {
            try jsonValue(CommitAttachment.self, from: $0.body)
        }
        // The Hub refuses an empty note (minLength), as it refuses no note.
        guard !attachments.isEmpty || commit.url != nil || !(commit.userNote ?? "").isEmpty else {
            throw StoreError.refused("capture \(captureID) holds no file, url or note")
        }
        try db.setSeal(captureID: captureID, seal: Self.sealedSeal)
        commit.attachments = attachments
        commit.timeline = timeline
        try db.enqueue(.commitCapture(CommitCapture(mutationID: newID(), capture: commit)), state: .held)
        try db.settleHeld()
        return true
    }

    private func listed(_ row: CaptureSummary, waiting: Set<String>) throws -> Listed {
        let draft = try jsonValue(CaptureCommit.self, from: row.draft)
        let first = try row.firstFile.map { try jsonValue(CommitAttachment.self, from: $0) }
        return Listed(
            id: row.id, origin: draft.origin, createdAt: draft.createdAt, transfer: Self.transferOf(row),
            name: first?.originalFilename ?? (first == nil ? draft.url : nil), files: Int(row.files), refused: try refused(row.id, waiting: waiting)
        )
    }

    /// Holding the gate: the Capture as the Hub refused it; nil when its last Mutation is no refused capture.commit. waiting:
    /// the PDFs of the handwriting not queued yet.
    private func refused(_ captureID: String, waiting: Set<String>) throws -> Refused? {
        guard let commit = try db.lastOutbox(entity: EntityName.capture.rawValue, entityID: captureID),
              commit.op == captureCommit, let refusal = try db.refusalID(of: commit), let capture = try db.capture(id: captureID)
        else { return nil }
        let draft = try jsonValue(CaptureCommit.self, from: capture.draft)
        let here = try Set(db.attachments(captureID: captureID).map(\.sha256)).filter(files.has)
        let shared = try here.filter { try db.attachmentNames(sha256: $0, besides: captureID) }
        let inked = try here.subtracting(shared).filter { try db.inkNames(sha256: $0, waiting: waiting) }
        return Refused(
            captureID: captureID, refusal: refusal, waits: try db.waitsForTargets(commit),
            originals: here.subtracting(shared).subtracting(inked), inked: inked, hasText: draft.url != nil || !(draft.userNote ?? "").isEmpty,
            isShared: !shared.isEmpty,
            links: try db.linksToGo(to: captureID).count
        )
    }

    /// The transfer of a Capture as Android's transferOf reads it: the Hub's answer to its commit first, then its Blobs.
    static func transferOf(_ row: CaptureSummary) -> CaptureTransfer {
        let commit = row.commitState.flatMap { TransferState(rawValue: $0) }
        switch commit {
        case .rejected?: return .needsAttention
        case .previousHub?: return .previousHub
        case .acked?, .pulling?, .settled?: return .committed
        default:
            if row.retrying > 0 { return .retryWait }
            if row.uploading > 0 || commit == .pending { return .uploading }
            return .pending
        }
    }

    private func keep(_ captureID: String, _ kept: BlobFiles.Kept, _ file: NewFile) throws -> String {
        let name = file.filename.flatMap { $0.isEmpty ? nil : $0 }
        let canonical = name.map(nfc)
        let attachment = CommitAttachment(
            id: newID(), blobSHA256: kept.sha256, role: file.role, seq: file.seq, originalFilename: canonical,
            originalFilenameRaw: sameScalars(name, canonical) ? nil : name, declaredMime: file.declaredMime,
            capturedAt: file.capturedAt, capturedAtPrecision: file.capturedAtPrecision,
            capturedMonoNs: file.capturedMonoNs, cloudPolicy: file.cloudPolicy
        )
        let position = try db.attachmentCount(captureID: captureID)
        try db.addAttachment(
            LocalAttachment(
                id: attachment.id, captureID: captureID, position: position, sha256: kept.sha256,
                body: try jsonText(attachment)
            )
        )
        try db.addBlobIfAbsent(sha256: kept.sha256, size: kept.size, state: .waiting)
        return attachment.id
    }

    /// Holding the gate.
    private func requireOpen(_ captureID: String) throws {
        guard try db.capture(id: captureID)?.seal == Self.openSeal else {
            throw StoreError.refused("capture \(captureID) is not open")
        }
    }
}

/// String == compares canonical equivalence; the raw filename is kept when its code points differ.
private func sameScalars(_ first: String?, _ second: String?) -> Bool {
    switch (first, second) {
    case (nil, nil):
        true
    case (let first?, let second?):
        first.unicodeScalars.elementsEqual(second.unicodeScalars)
    default:
        false
    }
}
