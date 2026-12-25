import Foundation
import Wire

/// The side of the store the sync engine drives: what to upload and send next, and what the Hub answered. It keeps
/// Android's rules (data/SyncStore.kt) under the same names.
public final class SyncStore {
    public struct Upload: Sendable, Hashable {
        public let sha256: String
        public let size: Int64
        public let state: TransferState
        public let file: URL

        public init(sha256: String, size: Int64, state: TransferState, file: URL) {
            self.sha256 = sha256
            self.size = size
            self.state = state
            self.file = file
        }
    }

    public struct Outgoing: Sendable, Hashable {
        public let mutationID: String
        public let body: String
    }

    /// What the heartbeat reports of this device (device/status).
    public struct Backlog: Sendable, Hashable {
        public var pendingCaptures: Int64
        public var pendingMutations: Int64
        public var rejectedMutations: Int64
        public var cacheBytes: Int64
        public var blobBytes: Int64
    }

    public static let maxBatch = 200

    /// How many retry answers in a row a Mutation gets, its Blobs uploaded, before it goes to the rejected list.
    public static let commitRetries: Int64 = 3

    /// How long a settled Mutation is kept after its answer (D24); Android keeps the same.
    public static let sentRetentionDays: Int64 = 60

    private let db: StoreDatabase
    private let files: BlobFiles
    private let copies: HubCopies
    private let originals: Originals
    private let ink: InkQueue
    private let deviceID: () -> String?
    private let now: () -> Instant

    /// copies fetched from the Hub follow the feed this store pulls. deviceID gives the Device this iPad is paired as.
    public init(
        db: StoreDatabase, files: BlobFiles, copies: HubCopies, deviceID: @escaping () -> String?, now: @escaping () -> Instant
    ) {
        self.db = db
        self.files = files
        self.copies = copies
        originals = Originals(files: files, copies: copies)
        ink = InkQueue(db: db, files: files, copies: copies)
        self.deviceID = deviceID
        self.now = now
    }

    /// Queues the handwriting written while a pass held the store, or left by a process that died before it was queued.
    public func queueWrittenInk() throws {
        try ink.take()
    }

    /// The Hub this store syncs with, its base epoch and the feed cursor; nil before the first GET /v1/hub.
    public func standing() throws -> SyncMeta? {
        try db.meta()
    }

    /// Takes the epoch of the first GET /v1/hub as the base epoch; only epochChanged changes it later (D24).
    public func knowHub(hubID: String, epoch: String) throws {
        try db.inTransaction {
            if try db.meta() == nil {
                try db.putMeta(SyncMeta(hubID: hubID, epoch: epoch, cursor: 0))
            }
        }
    }

    /// The Hub answered 409 epoch_changed, as after a restore (D24): the cache goes, the feed is read from 0 under
    /// epoch, and every Mutation kept as sent goes to the Hub again ahead of the unsent ones, each group in its first
    /// order. The copy as seen of a layer.adopt stays behind it, held until the Hub answers it (#17). An unsent
    /// capture.commit counts its retry answers afresh, as the restored Hub gave none of them. The
    /// rejected list stays as it is: what it holds for a missing target goes again once the feed has it (applyPage), and
    /// whether to send any other again is the user's to decide.
    public func epochChanged(_ epoch: String) throws {
        try db.inTransaction {
            guard try db.restart(epoch: epoch) == 1 else {
                throw StoreError.notNow("the epoch changed before the Hub is known")
            }
            let carries = try db.outboxRows(in: unsentStates + keptAsSentStates, entity: EntityName.suggestion.rawValue)
                .compactMap { row in try db.carrySource(of: row).map { (row.mutationID, $0) } }
            try db.clearCache()
            var unsent = try db.outboxRows(in: unsentStates)
            let unsentAdopts = Set(unsent.filter { $0.op == layerAdopt }.map(\.entityID))
            for var row in try db.outboxRows(in: keptAsSentStates) {
                let copyAsSeen = row.savedLayer?.isCopyAsSeen == true
                let to = try TransferState.of(row.state).after(copyAsSeen ? .copyMayDiffer : .epochChanged)
                try db.requeue(seq: row.seq, to: to)
                if copyAsSeen, unsentAdopts.contains(row.entityID) {
                    row.state = to.column
                    unsent.append(row)
                }
            }
            for row in unsent.sorted(by: { $0.seq < $1.seq }) {
                try db.removeOutbox(seq: row.seq)
                try db.addOutbox(
                    mutationID: row.mutationID, op: row.op, entity: row.entity, entityID: row.entityID, body: row.body,
                    state: try TransferState.of(row.state), result: row.result, answeredAtMs: row.answeredAtMs
                )
            }
            for (mutationID, from) in carries {
                if let row = try db.outbox(mutationID: mutationID) { try db.noteCarry(from: from, seq: row.seq) }
            }
            // a copy as seen whose adopt gave way to it has no answer to wait for
            try db.settleHeld()
        }
    }

    /// The user confirmed pairing with a Hub other than the one this store synced with: the meta and the cache go,
    /// and so do the Mutations the previous Hub answered; those it refused go to the new Hub with the unsent, but for
    /// handwriting, which waits for the user to save it again, and a Relation to a Capture that is nowhere any more, which
    /// goes if the feed ever has it. A capture.commit the previous Hub answered stays apart as previous_hub and goes to no Hub again. What the
    /// previous Hub's answers started, a retention or retry answers in a row, means nothing to the new one; that a Hub
    /// took a commit still to send does (#218 decision 7). The copies fetched from the previous Hub go too, the kept ones
    /// with them.
    public func changeHub() throws {
        try ink.take()
        try db.inTransaction {
            // while the delete that tells of it is here still
            try db.forgetRefusedCreatesDeletedSince(answeredStates)
            let nowhere = try db.refusedLinksToNoCapture()
            try db.clearMeta()
            try db.clearCache()
            for adopt in try db.inkRows() where adopt.op == layerAdopt && adopt.isIn(unsentStates + [.rejected]) {
                for row in try db.copiesAsSeen(of: adopt.entityID) {
                    try db.move(seq: row.seq, to: try TransferState.of(row.state).after(.copyMayDiffer))
                }
            }
            try db.forgetAnswers()
            try db.removeExceptCommits(in: keptAsSentStates)
            for row in try db.outboxRows(in: keptAsSentStates) {
                try db.move(seq: row.seq, to: try TransferState.of(row.state).after(.hubChanged))
            }
            for link in nowhere { try db.loseTarget(link) }
            let stay = Set(nowhere.map(\.seq))
            for row in try db.outboxRows(in: [.rejected]) where row.op != layerSave && !stay.contains(row.seq) {
                try db.requeue(seq: row.seq, to: TransferState.rejected.after(.hubChanged))
            }
        }
        HeldPDFs(db: db, files: files, copies: copies).clear()
    }

    /// Keeps why the sync stopped until the user acts. Before the first GET /v1/hub nothing is kept.
    public func stop(_ reason: String) throws {
        try db.setStopped(reason)
    }

    /// The user acted on a stop, or the stop no longer holds: the next pass asks the Hub again.
    public func resume() throws {
        try db.setStopped(nil)
    }

    /// Sets a Mutation aside that makes the Hub refuse any batch it is in; the user sees it with the rejected.
    public func refuse(mutationID: String) throws {
        try db.inTransaction {
            guard let row = try db.outbox(mutationID: mutationID) else { return }
            let from = try TransferState.of(row.state)
            let to = from.after(.unsendable)
            if to != from {
                try db.move(seq: row.seq, to: to)
                if row.op == layerAdopt { try db.adoptAnswered(row, refused: true, remembered: false) }
                try db.forgetRefusedCreatesDeletedSince()
                try db.settleHeld()
            }
        }
    }

    /// Forgets settled Mutations answered more than sentRetentionDays ago (D24). An answer the Hub decided starts the
    /// retention again, a duplicate only when no answer came before. A capture.commit is kept.
    @discardableResult
    public func forgetSent() throws -> Int {
        try db.inTransaction {
            try db.forgetRefusedCreatesDeletedSince(answeredStates)
            return try db.forget(answeredBefore: now().millisecondsSinceEpoch - Self.sentRetentionDays * 86_400_000)
        }
    }

    /// The cached rows of entities, one read.
    public func cached(_ entities: [String]) throws -> [CachedRow] {
        try db.inTransaction { try entities.flatMap { try db.cachedRows(entity: $0) } }
    }

    /// The rows the shelf is read from: the cached ones, and what is written here that the Hub has not told of, as a layer
    /// with ink. So the rendition it was written on stays the one that opens, and it does not go from the screen as a newer
    /// one comes, refused handwriting neither.
    public func shelfRows() throws -> [CachedRow] {
        let written = try files.written.entries().map(\.note.save)
        return try db.inTransaction {
            let queued = try db.inkRows(in: overlaidStates + [.rejected]).compactMap(\.savedLayer)
            let rows = try MaterialShelf.entities.flatMap { try db.cachedRows(entity: $0) }
            return try rows + (queued + written).map { save in
                let layer: [String: JSONValue] = [
                    "id": .string(save.layer.id), "target_blob_sha256": .string(save.layer.targetBlobSHA256),
                    "page_number": .integer(save.layer.pageNumber), "author_device_id": .string(deviceID() ?? ""), "rev": .integer(0),
                    "drawing_blob": .string(save.layer.drawingBlob), "strokes_blob": .string(save.layer.strokesBlob), "has_ink": .bool(true),
                ]
                return CachedRow(entity: EntityName.annotationLayer.rawValue, id: save.layer.id, rev: 0, data: try jsonText(layer))
            }
        }
    }

    public func backlog() throws -> Backlog {
        Backlog(
            pendingCaptures: try db.unacknowledged(),
            pendingMutations: try db.count(in: unsentStates) + Int64(files.written.entries().count),
            rejectedMutations: try db.count(in: [.rejected]) - Int64(db.supersededInk().count),
            cacheBytes: try db.cacheBytes(),
            blobBytes: try db.blobBytes()
        )
    }

    /// Blobs the Hub does not have yet, oldest first.
    public func uploads() throws -> [Upload] {
        try db.unstoredBlobs().map { row in
            Upload(sha256: row.sha256, size: row.size, state: try TransferState.of(row.state), file: originals.file(row.sha256))
        }
    }

    public func onUpload(sha256: String, event: BlobEvent) throws {
        if event == .copyLost {
            return try lose(sha256)
        }
        let waiting = try event == .sessionLost ? files.written.targets() : []
        try db.inTransaction {
            if event == .sessionLost, try askAgain(for: sha256, waiting: waiting) { return }
            try moveBlob(sha256, event)
        }
    }

    /// Has the Hub asked again for each PDF written on that did not get there, before any of it is uploaded.
    public func askAgainForPDFs() throws {
        let waiting = try files.written.targets()
        try db.inTransaction {
            for sha256 in try db.inkTargets(waiting: waiting) { _ = try askAgain(for: sha256, waiting: waiting) }
        }
    }

    /// Sends the saves on the PDF sha256 to the Hub again before an upload of it opens (anew): the user may have purged the
    /// PDF since, the Hub then refuses them, and bytes sent first would have brought PDF and handwriting back (#17). That
    /// the PDF is not stored tells that a Hub asked for it, whatever became of the save it asked with. A save takes back the
    /// retry answer it had, as no upload was accepted after it. False when no handwriting is on sha256, or a Capture on its
    /// way needs it too.
    private func askAgain(for sha256: String, waiting: Set<String>) throws -> Bool {
        guard let state = try db.blob(sha256: sha256)?.state, state != TransferState.stored.column,
              try db.inkTargets(waiting: waiting).contains(sha256), try !db.captureStillNeeds(sha256: sha256)
        else { return false }
        for row in try db.inkRows(in: [.held]) where row.retries > 0 && row.savedLayer?.layer.targetBlobSHA256 == sha256 {
            try db.retried(seq: row.seq, to: .held, retries: row.retries - 1)
        }
        try db.moveBlob(sha256: sha256, to: try TransferState.of(state).after(.askedAgain))
        try db.settleHeld()
        return true
    }

    /// The next batch of POST /v1/mutations: pending Mutations in the order they were made, but handwriting of an op in
    /// withheld, or behind some of its page that waits, and the accept of a carry_ink that waits for handwriting. A batch ends with a layer.adopt, as its answer decides whether the
    /// copy as seen goes right behind it.
    public func nextBatch(max: Int = SyncStore.maxBatch, withholding withheld: Set<String> = []) throws -> [Outgoing] {
        let waits = try db.inkThatWaits(withholding: withheld).union(db.carriesThatWait())
        var batch: [Outgoing] = []
        for row in try db.pending(max: max + waits.count) where !waits.contains(row.seq) && batch.count < max {
            batch.append(Outgoing(mutationID: row.mutationID, body: row.body))
            if row.op == layerAdopt { break }
        }
        return batch
    }

    /// The Mutation the next batch starts with.
    public func firstPending(withholding withheld: Set<String> = []) throws -> String? {
        try nextBatch(max: 1, withholding: withheld).first?.mutationID
    }

    /// Whether handwriting waits to go, which only a Hub that applies its ops may get.
    public func hasInkToSend() throws -> Bool {
        try !db.inkRows(in: unsentStates).isEmpty
    }

    public func onResults(_ results: [MutationResult]) throws {
        try db.inTransaction {
            for result in results {
                try answer(result)
            }
            try db.forgetRefusedCreatesDeletedSince()
            try db.settleHeld()
        }
    }

    /// Marks the start of a pull: Mutations applied before it leave the overlay when it finishes.
    public func beginPull() throws {
        try db.inTransaction { try moveAll(.acked, .pullBegun) }
    }

    /// Writes one changes page over entity_cache and moves the cursor; the last page finishes the pull. Rows of every
    /// entity are kept, so a later version reads the ones this version does not without a since=0. A row is kept as
    /// the text the Hub sent (client.sql). Once the cache holds the whole feed again, the copies of Blobs no row opens
    /// go, kept or not: that is how a purge reaches them. Before that, as after an epoch change, the cache does not
    /// tell. The Blobs named are read with the page, so a page whose cache cannot be read is not written, and only
    /// while a copy is here, as on Android; the prune itself fails nothing: a copy it leaves goes at the next whole pull.
    /// That the PDF under refused handwriting was purged is kept with each page, as its tombstone comes once.
    /// What was refused for a missing target goes again with the last page, once the cache has the target (#253).
    public func applyPage(_ received: ReceivedPage) throws {
        let page = received.page
        var named: Set<String>?
        // read before the transaction, as who writes may wait for it. What is written after loses no more than a transfer row
        let held = try files.written.held()
        try db.inTransaction {
            guard try db.setCursor(page.nextSince) == 1 else {
                throw StoreError.notNow("a changes page arrived before the Hub is known")
            }
            let refused = try db.refusedInkTargets()
            var gone: Set<String> = []
            for (change, text) in zip(page.changes, received.rowTexts) {
                if let text, !change.deleted {
                    try db.putCached(CachedRow(entity: change.entity.rawValue, id: change.id, rev: change.rev, data: text))
                } else {
                    if !refused.isEmpty { gone.formUnion(try db.targets(refused, namedBy: change.entity.rawValue, change.id)) }
                    try db.removeCached(entity: change.entity.rawValue, id: change.id)
                }
            }
            try db.notePurges(among: refused, gone: gone, isWhole: !page.hasMore)
            if !page.hasMore {
                try moveAll(.pulling, .pullDone)
                // no answer comes any more to a create and its delete that an earlier build left here answered
                try db.forgetRefusedCreatesDeletedSince(answeredStates)
                try sendAgainWhatFoundItsTargets()
                // not told which Device this is, as when the Keychain cannot be read, it leaves them to the next pull
                if let device = deviceID() { try db.forgetPurgedInk(device: device) }
                try db.forgetUnnamedBlobs(waiting: held)
                if !copies.isEmpty { named = try opened() }
            }
        }
        if let named {
            try HeldPDFs(db: db, files: files, copies: copies).hold { copies.prune(named: named.union($0)) }
        }
    }

    /// Sends each capture.commit and Relation again that the Hub refused with link_target_missing and whose every target
    /// the cache now holds: after a restore a target comes back with the device that made it, or later from this one
    /// (#253). The Hub judges it anew. A target in the trash is there for the Hub too, and a purged one leaves no row, so
    /// what can never be taken is not asked for again. One whose row the user deleted since stays, whatever its targets.
    /// A body this build cannot read stays as well: thrown here, it would stop every pull.
    private func sendAgainWhatFoundItsTargets() throws {
        for row in try db.outboxRows(in: [.rejected]) {
            guard decidedResult(row.result)?["reason"] == .string(RejectReason.linkTargetMissing.rawValue),
                  let targets = try? jsonValue(Mutation.self, from: row.body).targets, !targets.isEmpty,
                  try targets.allSatisfy(isCached),
                  try db.lastOutbox(entity: row.entity, entityID: row.entityID)?.op != "delete"
            else { continue }
            try db.sendAgain(row, state: TransferState.rejected.after(.targetsBack))
        }
    }

    /// Whether the cache holds the row ref, "entity:id", names.
    private func isCached(_ ref: String) throws -> Bool {
        guard let colon = ref.firstIndex(of: ":") else { return false }
        return try db.cached(entity: String(ref[..<colon]), id: String(ref[ref.index(after: colon)...])) != nil
    }

    /// The Blobs a screen may open: each cached Attachment's, each cached layer's drawing and strokes, and each cached
    /// Artifact's body. A row this build cannot
    /// read names every sha256 its text holds, so their copies stay.
    private func opened() throws -> Set<String> {
        var named: Set<String> = []
        for row in try db.cachedRows(entity: EntityName.attachment.rawValue) {
            if let attachment = try? jsonValue(Attachment.self, from: row.data) {
                named.insert(attachment.blobSHA256)
            } else {
                named.formUnion(Self.sha256s(in: row.data))
            }
        }
        for row in try db.cachedRows(entity: EntityName.annotationLayer.rawValue) {
            named.formUnion(StoreDatabase.inkPayload(of: row))
        }
        for row in try db.cachedRows(entity: EntityName.artifact.rawValue) {
            if let artifact = try? jsonValue([String: JSONValue].self, from: row.data), case .string(let blob)? = artifact["content_blob"] {
                named.insert(blob)
            } else {
                named.formUnion(Self.sha256s(in: row.data))
            }
        }
        return named
    }

    /// Every run of 64 lowercase hex characters in text.
    static func sha256s(in text: String) -> Set<String> {
        var found: Set<String> = []
        var run: [UInt8] = []
        for byte in text.utf8 {
            if (48...57).contains(byte) || (97...102).contains(byte) {
                run.append(byte)
                continue
            }
            if run.count == 64 { found.insert(String(decoding: run, as: UTF8.self)) }
            run = []
        }
        if run.count == 64 { found.insert(String(decoding: run, as: UTF8.self)) }
        return found
    }

    private func answer(_ result: MutationResult) throws {
        guard let row = try db.outbox(mutationID: result.mutationID) else { return }
        let decided = result.decided()
        let event: OutboxEvent?
        switch decided.result {
        case .applied:
            event = .applied
        case .conflict:
            event = (decided.appliedFields ?? []).isEmpty ? .conflicted : .partlyApplied
        case .rejected where takenBefore(row, decided.reason):
            event = .applied
        case .rejected:
            event = (decided.conflictRecordIDs ?? []).isEmpty ? .refused : .recorded
        case .retry:
            event = try missingBlobsEvent(row, missing: result.missingBlobs ?? [])
        case .duplicate, .notAttempted:
            event = nil
        }
        guard let event else { return }
        let from = try TransferState.of(row.state)
        let to = from.after(event)
        if to == from { return }
        let missing = Self.isAskedForBlobs(row) ? result.missingBlobs ?? [] : []
        switch event {
        case .blobsMissing:
            try db.retried(seq: row.seq, to: to, retries: row.retries + 1)
            for sha256 in missing {
                try db.addBlobIfAbsent(sha256: sha256, size: originals.size(sha256), state: .stored)
                try moveBlob(sha256, .hubLostBlob)
            }
            try uploadInkBehind(row)
            try db.settleHeld()
        case .blobsPartlyGone:
            let copies = try copies(captureID: row.entityID)
            try db.replaceCommit(row, without: copies.gone, state: to)
            for sha256 in copies.left {
                try db.addBlobIfAbsent(sha256: sha256, size: files.size(sha256), state: .stored)
            }
            try hubLost(missing)
            try db.settleHeld()
        case .blobsGone:
            try db.end(seq: row.seq, to: to, result: try jsonText(result))
            try hubLost(missing)
        case .retriesSpent:
            try db.end(seq: row.seq, to: to, result: try jsonText(result))
        default:
            let kept = try event == .refused ? row.refusal(result) : jsonText(result)
            if result.result == .duplicate {
                try db.remembered(seq: row.seq, to: to, result: kept, nowMs: now().millisecondsSinceEpoch)
            } else {
                try db.decided(seq: row.seq, to: to, result: kept, nowMs: now().millisecondsSinceEpoch)
            }
        }
        // the Hub may be restored again before the feed told what was accepted
        if let from = row.notedCarry { try db.noteCarry(from: from, seq: row.seq) }
        if row.op == layerAdopt {
            try db.adoptAnswered(row, refused: to == .rejected, remembered: result.result == .duplicate)
        }
        if event == .applied, let save = row.savedLayer {
            for refused in try db.refusedInk(id: save.layer.id, before: row.seq, base: save.baseStrokes) {
                try db.removeOutbox(seq: refused.seq)
            }
        }
    }

    /// The Hub lost the Blobs of the save in row, so most likely those of the later saves of its page too: they go up in the
    /// same round. One refusal at a time, a page of many saves would take a pass for each to come back.
    private func uploadInkBehind(_ row: OutboxRow) throws {
        guard row.op == layerSave else { return }
        let names = row.inkNames
        for later in try db.inkRows(in: [.pending]) where later.seq > row.seq && !later.inkNames.isDisjoint(with: names) {
            guard let save = later.savedLayer else { continue }
            for sha256 in InkBlobs(save.layer).payload where originals.has(sha256) {
                try moveBlob(sha256, .hubLostBlob)
            }
        }
    }

    /// Whether an id_reuse says that the Hub has the Capture. Only this device makes its id, and a new commit names only
    /// files the one before did (replaceCommit), so once a Hub took one, other content under the id is that Capture with
    /// at least the files of row, but those purged there (#218).
    private func takenBefore(_ row: OutboxRow, _ reason: RejectReason?) -> Bool {
        row.op == "capture.commit" && row.answeredAtMs != nil && reason == .idReuse
    }

    /// Blobs the Hub does not have, some of them gone here: each goes up again, or its row goes once no Capture on its
    /// way needs it.
    private func hubLost(_ missing: [String]) throws {
        for sha256 in missing {
            if try originals.has(sha256) || db.stillNeed(sha256: sha256) {
                try moveBlob(sha256, .hubLostBlob)
            } else {
                try db.removeBlob(sha256: sha256)
            }
        }
    }

    /// The Blobs of a Capture whose copy is on this device, and those whose copy is gone.
    private func copies(captureID: String) throws -> (left: Set<String>, gone: Set<String>) {
        let named = Set(try db.attachments(captureID: captureID).map(\.sha256))
        let left = named.filter(files.has)
        return (left, named.subtracting(left))
    }

    /// The Mutations whose retry missing_blobs names Blobs of this device's.
    private static func isAskedForBlobs(_ row: OutboxRow) -> Bool {
        row.op == "capture.commit" || row.op == layerSave
    }

    /// What a retry does to its Mutation. It uploads the Blobs the Hub asks for and goes again, unless this is its
    /// commitRetries-th retry answer in a row or a copy is gone: then it is refused, and what is behind it goes on. An
    /// upload that fails meanwhile is no answer and keeps it held, so it does not count.
    ///
    /// Only a capture.commit goes on without the copies that are gone, and only one that has answered_at_ms: a Hub took it,
    /// and a purge or "공간 확보" took them (#218 decision 7). A layer.save never does: its drawing and strokes are the
    /// handwriting, and without the PDF the Hub would hold handwriting on nothing (#17).
    private func missingBlobsEvent(_ row: OutboxRow, missing: [String]) throws -> OutboxEvent {
        if row.op == "capture.commit", row.answeredAtMs != nil {
            let copies = try copies(captureID: row.entityID)
            if !copies.left.isEmpty && !copies.gone.isEmpty { return .blobsPartlyGone }
        }
        let here = row.op == layerSave ? originals.has : files.has
        if Self.isAskedForBlobs(row), !missing.allSatisfy(here) { return .blobsGone }
        if row.retries + 1 >= Self.commitRetries { return .retriesSpent }
        return .blobsMissing
    }

    private func moveBlob(_ sha256: String, _ event: BlobEvent) throws {
        guard let row = try db.blob(sha256: sha256) else { return }
        let from = try TransferState.of(row.state)
        let to = from.after(event)
        if to == from { return }
        try db.moveBlob(sha256: sha256, to: to)
        if to == .stored {
            try db.settleHeld()
        }
    }

    /// The uploader found the copy of a Blob the Hub does not have yet gone, or the Hub found the bytes it got
    /// different. Hashed again here, a copy that still holds its bytes is uploaded again; otherwise the file and its
    /// row go.
    private func lose(_ sha256: String) throws {
        let state = try db.blob(sha256: sha256)?.state
        if state == nil || state == TransferState.stored.column { return }
        if try originals.verifyOrDrop(sha256) {
            return try db.inTransaction { try moveBlob(sha256, .sessionLost) }
        }
        try db.inTransaction {
            if try db.blob(sha256: sha256)?.state == TransferState.stored.column { return }
            try db.removeBlob(sha256: sha256)
            try db.settleHeld()
        }
    }

    private func moveAll(_ state: TransferState, _ event: OutboxEvent) throws {
        let to = state.after(event)
        for row in try db.outboxRows(in: [state]) {
            try db.move(seq: row.seq, to: to)
        }
    }
}
