import Foundation
import Wire

/// The Blobs one Outbox row or cached annotation_layer row names (#17).
struct InkBlobs: Sendable, Hashable {
    /// The drawing and the strokes: they are the handwriting, so nothing goes without them.
    var payload: Set<String> = []
    /// The PDF written on. The Hub mostly has it, and asks for it only after a restore from a backup older than it.
    var target: String?

    init(_ revision: LayerRevision) {
        payload = [revision.drawingBlob, revision.strokesBlob]
        target = revision.targetBlobSHA256
    }

    init(_ layer: AnnotationLayer) {
        payload = [layer.drawingBlob, layer.strokesBlob]
    }
}

extension OutboxRow {
    var isInk: Bool {
        entity == EntityName.annotationLayer.rawValue
    }

    /// What the row reads or writes of a page's handwriting. Two rows that share a name are of one page, so the later waits
    /// for the earlier; a mutation_id is one too, as it names the sibling its save may have become.
    var inkNames: Set<String> {
        guard isInk else { return [] }
        switch try? jsonValue(Mutation.self, from: body) {
        case .saveLayer(let save): return [save.layer.id, save.mutationID, InkPage(save.layer).name]
        case .adoptLayer(let adopt): return [adopt.id, adopt.sourceID]
        case .resolveLayer(let resolve): return [resolve.siblingID, resolve.originalID]
        default: return [entityID]
        }
    }

    /// The layer.save this row holds; nil for any other row, and for one whose body this build cannot read.
    var savedLayer: SaveLayer? {
        guard op == layerSave, case .saveLayer(let save)? = try? jsonValue(Mutation.self, from: body) else { return nil }
        return save
    }

    var isOnItsWayOrKept: Bool {
        isIn(unsentStates) || isIn(keptAsSentStates)
    }

    func isIn(_ states: [TransferState]) -> Bool {
        states.contains { $0.column == state }
    }
}

extension SaveLayer {
    /// Whether this is the copy as seen, kept beside a layer.adopt: the copy's first look, made from itself. The user's own
    /// saves never have the strokes they were made from (Handwriting.save).
    var isCopyAsSeen: Bool {
        baseStrokes == layer.strokesBlob
    }
}

/// One page of a PDF.
public struct InkPage: Sendable, Hashable {
    /// The sha256 of the PDF.
    public let target: String
    /// Counted from 1.
    public let number: Int64

    public init(target: String, number: Int64) {
        self.target = target
        self.number = number
    }

    init(_ revision: LayerRevision) {
        self.init(target: revision.targetBlobSHA256, number: revision.pageNumber)
    }

    init(_ layer: AnnotationLayer) {
        self.init(target: layer.targetBlobSHA256, number: layer.pageNumber)
    }

    var name: String {
        "\(target)|\(number)"
    }
}

let layerSave = "layer.save"
let layerAdopt = "layer.adopt"
let layerResolve = "layer.resolve"

/// The rows of mutation_outbox that hold a layer.save, in SQL.
private let isSave = "entity = 'annotation_layer' AND op = 'layer.save'"

/// A member of the layer a layer.save holds, in SQL: thousands of rows are too many to decode. Null for a body that does
/// not read.
private func ofLayer(_ member: String, of row: String = "mutation_outbox") -> String {
    "CASE WHEN json_valid(\(row).body) THEN json_extract(\(row).body, '$.layer.\(member)') END"
}

/// Whether a layer.save needs the PDF it is on, in SQL: one on its way or kept as sent, as a restored Hub may ask for it, and
/// a refused one, which is drawn on it until the user saves it again or drops it. Not one refused because the PDF was
/// purged, nor one whose PDF was purged since (notePurges): what the user purged does not stay for its sake.
private let needsPDF = "(state <> 'rejected' OR NOT \(refusedAsPurged) AND COALESCE(\(targetPurged), 0) = 0)"

/// Whether the Hub refused a rejected row because its target was purged, in SQL. A duplicate's reason is its original's
/// (decidedResult).
private let refusedAsPurged = """
    COALESCE(CASE WHEN json_valid(result) THEN CASE json_extract(result, '$.result')
        WHEN 'duplicate' THEN json_extract(result, '$.original.reason') ELSE json_extract(result, '$.reason') END END, '')
        IN ('deleted', 'link_target_missing')
    """

/// The member the device adds to the refusal it keeps of a layer.save, in SQL: 1 when the PDF was purged since, 0 when it is
/// in the feed again after a purge, NULL when neither was seen.
private let targetPurged = "CASE WHEN json_valid(result) THEN json_extract(result, '$.target_purged') END"

extension StoreDatabase {
    /// The Blobs the Hub needs before it can take the Mutation of row: a capture.commit's files, and a layer.save's
    /// drawing and strokes, with the PDF once the Hub asked for it, which is when it has a transfer row.
    func blobsNamed(by row: OutboxRow) throws -> Set<String> {
        if row.op == "capture.commit" {
            return Set(try attachments(captureID: row.entityID).map(\.sha256))
        }
        guard let save = row.savedLayer else { return [] }
        let ink = InkBlobs(save.layer)
        guard let target = ink.target, try blob(sha256: target) != nil else { return ink.payload }
        return ink.payload.union([target])
    }

    /// Every Blob the handwriting on this device is made of: the drawing and strokes of each layer.save in the Outbox, a
    /// refused one too, and of each cached layer, and each PDF it needs (inkTargets).
    ///
    /// waiting is what is not queued yet (WrittenInk.targets). Whoever asks before a deletion asks with it, and deletes the
    /// file while nothing can be written (WrittenInk.locked).
    func inkBlobs(waiting: Set<String>) throws -> Set<String> {
        var named = try inkTargets(waiting: waiting)
        let rows = try connection.rows(
            """
            SELECT \(ofLayer("drawing_blob")) AS drawing, \(ofLayer("strokes_blob")) AS strokes
            FROM mutation_outbox WHERE \(isSave)
            """
        )
        for row in rows {
            named.formUnion(row.values.values.compactMap { if case .text(let sha256) = $0 { sha256 } else { nil } })
        }
        for row in try cachedRows(entity: EntityName.annotationLayer.rawValue) { named.formUnion(Self.inkPayload(of: row)) }
        return named
    }

    /// Whether inkBlobs has sha256.
    func inkNames(sha256: String, waiting: Set<String>) throws -> Bool {
        if waiting.contains(sha256) { return true }
        let saved = try connection.rows(
            """
            SELECT EXISTS (SELECT 1 FROM mutation_outbox WHERE \(isSave) AND instr(body, ?1) > 0
                AND (\(needsPDF) OR \(ofLayer("drawing_blob")) = ?1 OR \(ofLayer("strokes_blob")) = ?1)) AS named
            """,
            [.text(sha256)]
        ).first?.integer("named") == 1
        return try saved || cached(entity: EntityName.annotationLayer.rawValue, holding: sha256)
            .contains { Self.inkPayload(of: $0).contains(sha256) }
    }

    /// The drawing and strokes of a cached layer; every sha256 in the row when this build cannot read it.
    static func inkPayload(of row: CachedRow) -> Set<String> {
        (try? jsonValue(AnnotationLayer.self, from: row.data)).map { InkBlobs($0).payload } ?? SyncStore.sha256s(in: row.data)
    }

    /// The PDFs that the handwriting here needs, queued or waiting.
    func inkTargets(waiting: Set<String>) throws -> Set<String> {
        let rows = try connection.rows(
            "SELECT DISTINCT \(ofLayer("target_blob_sha256")) AS target FROM mutation_outbox WHERE \(isSave) AND \(needsPDF)"
        )
        return waiting.union(rows.compactMap { $0.text("target") })
    }

    /// Whether the refused saves of rows need the PDF target, and no other save does.
    func isHeld(_ target: String, byRefused rows: [OutboxRow]) throws -> Bool {
        let seqs = Set(rows.map(\.seq))
        let holding = try connection.rows(
            "SELECT seq FROM mutation_outbox WHERE \(isSave) AND \(needsPDF) AND \(ofLayer("target_blob_sha256")) = ?", [.text(target)]
        ).map { try $0.requiredInteger("seq") }
        return !holding.isEmpty && seqs.isSuperset(of: holding)
    }

    /// Whether a row of the feed names the PDF target.
    func feedNames(_ target: String) throws -> Bool {
        try namesPDFs.contains { try !cached(entity: $0, holding: target).isEmpty }
    }

    /// Every row of handwriting. A page is read, and a save made, without it: thousands are kept as sent (D24).
    func inkRows() throws -> [OutboxRow] {
        try outboxRows(entity: EntityName.annotationLayer.rawValue)
    }

    func inkRows(in states: [TransferState]) throws -> [OutboxRow] {
        try outboxRows(in: states, entity: EntityName.annotationLayer.rawValue)
    }

    /// The rows of handwriting made for the layer id.
    func inkRows(of id: String) throws -> [OutboxRow] {
        try outboxRows(entity: EntityName.annotationLayer.rawValue, entityID: id)
    }

    /// The last save kept as sent in one of the layers ids.
    func lastKeptSave(in ids: [String]) throws -> OutboxRow? {
        try outboxRows(
            """
            WHERE \(isSave) AND entity_id IN (\(placeholders(ids.count))) AND state IN ('acked', 'pulling', 'settled')
            ORDER BY seq DESC LIMIT 1
            """,
            ids.map { .text($0) }
        ).first
    }

    func cachedLayers() throws -> [AnnotationLayer] {
        try cachedRows(entity: EntityName.annotationLayer.rawValue).compactMap { try? jsonValue(AnnotationLayer.self, from: $0.data) }
    }

    func cachedLayers(on page: InkPage) throws -> [AnnotationLayer] {
        try cached(entity: EntityName.annotationLayer.rawValue, holding: page.target)
            .compactMap { try? jsonValue(AnnotationLayer.self, from: $0.data) }
            .filter { InkPage($0) == page }
    }

    /// Whether a layer.save still to go names sha256.
    func inkStillNeeds(sha256: String) throws -> Bool {
        try inkRows(in: unsentStates).contains { row in
            guard let save = row.savedLayer else { return false }
            let ink = InkBlobs(save.layer)
            return ink.payload.contains(sha256) || ink.target == sha256
        }
    }

    // MARK: the order of a page

    /// The seqs of the handwriting that may not go now: held, of an op in withheld, or behind one that may not and is of the
    /// same page. Nothing else waits for them.
    func inkThatWaits(withholding withheld: Set<String>) throws -> Set<Int64> {
        var waits: Set<Int64> = []
        var ahead: Set<String> = []
        for row in try inkRows(in: unsentStates) {
            let names = row.inkNames
            guard row.state == TransferState.held.column || withheld.contains(row.op) || !names.isDisjoint(with: ahead) else { continue }
            waits.insert(row.seq)
            ahead.formUnion(names)
        }
        return waits
    }

    // MARK: the copy as seen (HARNESS "앱이 지킬 것")

    /// The copies as seen of the layer id.
    func copiesAsSeen(of id: String) throws -> [OutboxRow] {
        try inkRows(of: id).filter { $0.savedLayer?.isCopyAsSeen == true }
    }

    /// The Hub answered the layer.adopt of adopted. One that made the copy after a restore may have copied an older look of
    /// the source than the user adopted, and one that refused made none: then the copy as seen goes, the refused adopt giving
    /// way to it, and the Hub judges it. That a Hub remembers the adopt does not tell which look it copied, as the answer
    /// before may have been lost; but a save made from the copy as seen takes what the user saw there by itself.
    func adoptAnswered(_ adopted: OutboxRow, refused: Bool, remembered: Bool) throws {
        let seen = try copiesAsSeen(of: adopted.entityID)
        for row in seen {
            let state = try TransferState.of(row.state)
            if refused {
                try move(seq: row.seq, to: state.after(.copyMayDiffer))
            } else if remembered, try isWrittenOn(row) {
                try move(seq: row.seq, to: state.after(.copyNeedNotGo))
            }
        }
        if refused {
            if !seen.isEmpty { try removeOutbox(seq: adopted.seq) }
        } else if let answered = try outbox(seq: adopted.seq)?.answeredAtMs {
            for row in seen { try setAnswered(seq: row.seq, at: answered) }
        }
    }

    /// Whether a save made from the strokes of the copy as seen is here that a Hub took. One without an answer may never have
    /// gone, or come back for its files, and the user may take it back then: nothing would hold those strokes.
    private func isWrittenOn(_ copy: OutboxRow) throws -> Bool {
        try inkRows(of: copy.entityID).contains { row in
            guard let save = row.savedLayer, !save.isCopyAsSeen, !row.isIn([.rejected]), row.answeredAtMs != nil else { return false }
            return save.baseStrokes == copy.savedLayer?.layer.strokesBlob
        }
    }

    // MARK: refused saves

    /// The refused saves that a later save, whatever its state, was made from: its strokes are theirs but for what the user
    /// erased since.
    func supersededInk() throws -> Set<Int64> {
        Set(try connection.rows(
            """
            SELECT seq FROM mutation_outbox WHERE \(isSave) AND state = 'rejected' AND EXISTS (
                SELECT 1 FROM mutation_outbox later WHERE later.entity = mutation_outbox.entity
                    AND later.entity_id = mutation_outbox.entity_id AND later.op = 'layer.save' AND later.seq > mutation_outbox.seq
                    AND CASE WHEN json_valid(later.body) THEN json_extract(later.body, '$.base_strokes') END = \(ofLayer("strokes_blob"))
            )
            """
        ).map { try $0.requiredInteger("seq") })
    }

    /// The refused saves that the refused save of row was made from, one from another, the latest first: they go with it.
    func refusedInk(behind row: OutboxRow) throws -> [OutboxRow] {
        guard let save = row.savedLayer else { return [] }
        return try refusedInk(id: save.layer.id, before: row.seq, base: save.baseStrokes)
    }

    /// The refused saves that a save made from base in the layer id goes back to, the latest first.
    func refusedInk(id: String, before seq: Int64, base: String?) throws -> [OutboxRow] {
        var base = base, seq = seq, found: [OutboxRow] = []
        let refused = base == nil ? [] : try inkRows(of: id).filter { $0.isIn([.rejected]) }
        while let from = base, let row = refused.last(where: { $0.seq < seq && $0.savedLayer?.layer.strokesBlob == from }) {
            found.append(row)
            (base, seq) = (row.savedLayer?.baseStrokes, row.seq)
        }
        return found
    }

    // MARK: what a whole feed tells

    /// Forgets the saves and adopts kept as sent whose page was purged: sent to a restored Hub again they would bring back what
    /// the user purged. A save still to go stays: the Hub answers it, and the user is told.
    ///
    /// Two acts take a layer from the feed. A purge takes every layer of its page at once. A layer.resolve takes the one of
    /// two that was not chosen, and what is in the other may have come from a save that names the one that went. So a row
    /// goes only when nothing that remains of the feed's page is of the handwriting it belongs to (reached).
    func forgetPurgedInk(device: String) throws {
        if try outboxRows("WHERE entity = 'annotation_layer' AND state = 'settled' LIMIT 1", []).isEmpty { return }
        let unfound = try outboxRows(
            """
            WHERE entity = 'annotation_layer' AND op IN ('layer.save', 'layer.adopt') AND state = 'settled'
                AND answered_at_ms IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM entity_cache layer WHERE layer.entity = 'annotation_layer'
                        AND layer.id IN (mutation_outbox.entity_id, mutation_outbox.mutation_id)
                )
            """,
            []
        )
        var pages: [InkPage: Set<String>] = [:]
        for row in unfound {
            let save = try row.savedLayer ?? inkRows(of: row.entityID).compactMap(\.savedLayer).first
            if let page = save.map({ InkPage($0.layer) }) {
                let names = try pages[page] ?? reached(on: page, device: device)
                pages[page] = names
                if names.contains(row.entityID) { continue }
            }
            try removeOutbox(seq: row.seq)
        }
    }

    /// The ids that lead to a layer the feed has of page. A save ties the layer it names to the sibling it may have made (its
    /// mutation_id). One that holds the strokes of a layer of this Device's may be in that layer, though the save that made it is
    /// forgotten; another Device's layer holds none of its saves. Strokes tie no save to another: every wholly erased page holds the same ones.
    private func reached(on page: InkPage, device: String) throws -> Set<String> {
        let layers = try cachedLayers(on: page)
        var ids = Set(layers.map(\.id))
        let strokes = Set(layers.filter { $0.hasInk && $0.authorDeviceID == device }.map(\.strokesBlob))
        var saves = try saves(on: page)
        while case let met = saves.filter({ save in
            ids.contains(save.layer.id) || ids.contains(save.mutationID) || strokes.contains(save.layer.strokesBlob)
        }), !met.isEmpty {
            met.forEach { ids.formUnion([$0.layer.id, $0.mutationID]) }
            let found = Set(met.map(\.mutationID))
            saves.removeAll { found.contains($0.mutationID) }
        }
        return ids
    }

    /// Every save of page in the Outbox, whatever its state.
    private func saves(on page: InkPage) throws -> [SaveLayer] {
        try outboxRows(
            """
            WHERE \(isSave) AND instr(body, ?1) > 0 AND \(ofLayer("target_blob_sha256")) = ?1 AND \(ofLayer("page_number")) = ?2
            ORDER BY seq
            """,
            [.text(page.target), .integer(page.number)]
        ).compactMap(\.savedLayer)
    }

    /// Forgets the transfer of each Blob that no Capture holds and no handwriting here is made of, so that its file goes
    /// too (LocalCleanup.sweepUnnamed).
    func forgetUnnamedBlobs(waiting: Set<String>) throws {
        let unnamed = try blobsOfNoCapture()
        if unnamed.isEmpty { return }
        for sha256 in try unnamed.subtracting(inkBlobs(waiting: waiting)) {
            try removeBlob(sha256: sha256)
        }
    }

    // MARK: a PDF purged after its handwriting was refused

    /// The PDFs that refused handwriting is on.
    func refusedInkTargets() throws -> Set<String> {
        let rows = try connection.rows(
            "SELECT DISTINCT \(ofLayer("target_blob_sha256")) AS target FROM mutation_outbox WHERE \(isSave) AND state = 'rejected'"
        )
        return Set(rows.compactMap { $0.text("target") })
    }

    /// Which of targets the feed's row of entity and id named, to be asked before its tombstone takes it from the cache. The
    /// cache does not have it after a restore; an Attachment made here is known all the same.
    func targets(_ targets: Set<String>, namedBy entity: String, _ id: String) throws -> Set<String> {
        guard namesPDFs.contains(entity) else { return [] }
        let row = try cached(entity: entity, id: id)
        let here = entity == EntityName.attachment.rawValue
            ? try connection.rows("SELECT sha256 FROM local_attachment WHERE id = ?", [.text(id)]).first?.text("sha256") : nil
        return targets.filter { row?.data.contains($0) == true || $0 == here }
    }

    /// Notes on the refused saves of each of targets whether the user purged the PDF. gone: those that a tombstone of this page
    /// named; isWhole: the cache holds the whole feed.
    ///
    /// That no row names a PDF is no purge, as after a restore to before it came, or on another Hub. Two things tell of one:
    /// a tombstone of what named it, as only a purge takes the last, and that the Hub refused other handwriting on it for it.
    /// Once a row names the PDF again it is there, and what the Hub said before tells of no purge any more.
    func notePurges(among targets: Set<String>, gone: Set<String>, isWhole: Bool) throws {
        for target in targets {
            let saves = "\(isSave) AND state = 'rejected' AND instr(body, ?1) > 0 AND \(ofLayer("target_blob_sha256")) = ?1"
            func note(_ isPurged: Bool, where condition: String) throws {
                try connection.run(
                    """
                    UPDATE mutation_outbox SET result = json_set(COALESCE(result, '{}'), '$.target_purged', json('\(isPurged)'))
                    WHERE \(saves) AND (result IS NULL OR json_valid(result)) AND \(condition)
                    """,
                    [.text(target)]
                )
            }
            if try feedNames(target) {
                // A page before the last may leave the row that a later one takes away: that is no word against the Hub's.
                try note(false, where: isWhole ? "(\(refusedAsPurged) OR \(targetPurged) = 1)" : "\(targetPurged) = 1")
                continue
            }
            let wasRefused = try isWhole && !connection.rows(
                "SELECT 1 FROM mutation_outbox WHERE \(saves) AND \(refusedAsPurged) AND \(targetPurged) IS NOT 0 LIMIT 1", [.text(target)]
            ).isEmpty
            if gone.contains(target) || wasRefused { try note(true, where: "1") }
        }
    }
}

/// The rows of the feed that name a PDF. The Hub takes them away together as it purges one, in this order.
private let namesPDFs = [EntityName.artifact, .attachment, .annotationLayer].map(\.rawValue)

/// The copies of the PDFs that handwriting on this device needs, asked for at the moment others go. It waits for no pass:
/// the store is read as the last commit left it, while nothing is written, queued or saved again.
struct HeldPDFs {
    let db: StoreDatabase
    let files: BlobFiles
    let copies: HubCopies

    /// Holds the copies of the PDFs that handwriting needs, and of no other, then runs body on those and the ones open now.
    func hold(_ body: (Set<String>) -> Void) throws {
        try files.written.locked {
            let needed = try db.snapshot { try $0.inkTargets(waiting: files.written.targets()) }
            copies.hold(only: needed)
            body(needed.union(try files.written.held()))
        }
    }

    /// Every copy goes but those: the user's "내려받은 자료 지우기", and a move to another Hub. When the store does not read,
    /// what was held before stays.
    func clear() {
        files.written.locked {
            try? hold { _ in }
            copies.clear()
        }
    }
}

/// Where this device has the bytes of a Blob it may have to upload: its own originals, and for a PDF written on also the
/// copies fetched from the Hub.
struct Originals {
    let files: BlobFiles
    let copies: HubCopies

    func has(_ sha256: String) -> Bool {
        files.has(sha256) || copies.holds(sha256)
    }

    func file(_ sha256: String) -> URL {
        files.has(sha256) || !copies.holds(sha256) ? files.file(sha256) : copies.file(sha256)
    }

    func size(_ sha256: String) -> Int64 {
        files.has(sha256) || !copies.holds(sha256) ? files.size(sha256) : copies.size(sha256)
    }

    /// Whether a copy is here that still holds the bytes of sha256; one that does not goes.
    func verifyOrDrop(_ sha256: String) throws -> Bool {
        if try files.verify(sha256) { return true }
        try files.drop(sha256)
        return try copies.verifyOrDrop(sha256)
    }
}
