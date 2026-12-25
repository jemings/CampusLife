/// Where this device stands against its Hub (D3): the Hub's id, the base epoch and the changes-feed cursor. One row.
/// stopped says why the sync stopped until the user acts; nil while it runs.
public struct SyncMeta: Sendable, Hashable {
    public var hubID: String
    public var epoch: String
    public var cursor: Int64
    public var stopped: String?

    public init(hubID: String, epoch: String, cursor: Int64, stopped: String? = nil) {
        self.hubID = hubID
        self.epoch = epoch
        self.cursor = cursor
        self.stopped = stopped
    }
}

/// entity_cache: the Hub's last state of one changes-feed row. data is the row encoded again from the decoded page
/// (keys sorted, numbers as JSONValue holds them), not the text the Hub sent, which client.sql describes.
public struct CachedRow: Sendable, Hashable {
    public var entity: String
    public var id: String
    public var rev: Int64
    public var data: String

    public init(entity: String, id: String, rev: Int64, data: String) {
        self.entity = entity
        self.id = id
        self.rev = rev
        self.data = data
    }
}

/// mutation_outbox: one Mutation this device made; body is sent unchanged on every resend (D4). The retention of a
/// Mutation kept as sent starts at answeredAtMs (D24), which on a capture.commit still to send says that a Hub took it
/// before (#218); retries counts the retry answers a capture.commit got in a row from the Hub it still goes to.
public struct OutboxRow: Sendable, Hashable {
    public var seq: Int64
    public var mutationID: String
    public var op: String
    public var entity: String
    public var entityID: String
    public var body: String
    public var state: String
    public var result: String?
    public var answeredAtMs: Int64?
    public var retries: Int64
}

/// A local Capture with what its transfer state is read from: the state of its latest capture.commit, how many of its
/// files wait to retry or are uploading, how many files it holds and the body of its first.
struct CaptureSummary: Sendable, Hashable {
    var id: String
    var draft: String
    var commitState: String?
    var retrying: Int64
    var uploading: Int64
    var files: Int64
    var firstFile: String?
}

/// blob_transfer: one Blob file this device keeps, and how far its upload got.
public struct BlobRow: Sendable, Hashable {
    public var sha256: String
    public var size: Int64
    public var state: String
}

/// local_capture: a Capture made on this device; draft is its capture/commit without attachments.
struct LocalCapture: Hashable {
    var id: String
    var seal: String
    var draft: String
}

/// An Attachment of a local Capture with what its cleanup is decided by: the state of its Capture's capture.commit, nil
/// while there is none or this build does not know the state; whether the Hub's feed row of the Capture is here; and that
/// of the Attachment, nil before it came and once the Hub purged it.
struct KeptAttachment: Sendable, Hashable {
    var sha256: String
    var captureID: String
    var commitState: TransferState?
    var captureCached: Bool
    var feedRow: String?
}

/// local_attachment: an Attachment of a local Capture; body is its capture/commit_attachment JSON.
struct LocalAttachment: Hashable {
    var id: String
    var captureID: String
    var position: Int64
    var sha256: String
    var body: String
}

public enum StoreError: Error, Equatable, CustomStringConvertible {
    /// The store holds what this build never writes.
    case corrupt(String)
    /// The call does not hold for the store as it is now, as a page before the Hub is known.
    case notNow(String)
    /// The call is not allowed, or names what is not there.
    case refused(String)
    /// A write names a row not shown here, as an Item another device moved to the trash since it was drawn.
    case gone(String)

    public var description: String {
        switch self {
        case .corrupt(let text), .notNow(let text), .refused(let text), .gone(let text):
            text
        }
    }
}

extension SQLRow {
    func required(_ column: String) throws -> String {
        guard let value = text(column) else { throw StoreError.corrupt("\(column) is not text") }
        return value
    }

    func requiredInteger(_ column: String) throws -> Int64 {
        guard let value = integer(column) else { throw StoreError.corrupt("\(column) is not an integer") }
        return value
    }
}

let unsentStates: [TransferState] = [.held, .pending]

/// Mutations the Hub applied or kept in a ConflictRecord: what a restored Hub may have lost (D24).
let keptAsSentStates: [TransferState] = [.acked, .pulling, .settled]

/// Mutations the Hub answered: none of them is still to be sent.
let answeredStates: [TransferState] = keptAsSentStates + [.rejected]

/// The rows laid over the cache: not yet answered, or answered and not yet read back by a finished pull.
let overlaidStates: [TransferState] = [.held, .pending, .acked, .pulling]

func placeholders(_ count: Int) -> String {
    Array(repeating: "?", count: count).joined(separator: ", ")
}

func columns(_ states: [TransferState]) -> [SQLValue] {
    states.map { .text($0.column) }
}

// The queries of Android's DAOs (data/Daos.kt), one function each.
extension StoreDatabase {
    // MARK: meta

    func meta() throws -> SyncMeta? {
        try connection.rows("SELECT * FROM meta WHERE id = 0").first.map { row in
            SyncMeta(
                hubID: try row.required("hub_id"),
                epoch: try row.required("epoch"),
                cursor: try row.requiredInteger("cursor"),
                stopped: row.text("stopped")
            )
        }
    }

    func putMeta(_ meta: SyncMeta) throws {
        try connection.run(
            "INSERT OR REPLACE INTO meta (id, hub_id, epoch, cursor, stopped) VALUES (0, ?, ?, ?, ?)",
            [.text(meta.hubID), .text(meta.epoch), .integer(meta.cursor), meta.stopped.map(SQLValue.text) ?? .null]
        )
    }

    func clearMeta() throws {
        try connection.run("DELETE FROM meta")
    }

    func setCursor(_ cursor: Int64) throws -> Int {
        try connection.run("UPDATE meta SET cursor = ? WHERE id = 0", [.integer(cursor)])
    }

    func setStopped(_ stopped: String?) throws {
        try connection.run("UPDATE meta SET stopped = ? WHERE id = 0", [stopped.map(SQLValue.text) ?? .null])
    }

    /// Takes epoch as the base epoch and reads the feed from its start again (D24).
    func restart(epoch: String) throws -> Int {
        try connection.run("UPDATE meta SET epoch = ?, cursor = 0 WHERE id = 0", [.text(epoch)])
    }

    // MARK: entity_cache

    func putCached(_ row: CachedRow) throws {
        try connection.run(
            "INSERT OR REPLACE INTO entity_cache (entity, id, rev, data) VALUES (?, ?, ?, ?)",
            [.text(row.entity), .text(row.id), .integer(row.rev), .text(row.data)]
        )
    }

    func removeCached(entity: String, id: String) throws {
        try connection.run("DELETE FROM entity_cache WHERE entity = ? AND id = ?", [.text(entity), .text(id)])
    }

    func cached(entity: String, id: String) throws -> CachedRow? {
        try connection.rows("SELECT * FROM entity_cache WHERE entity = ? AND id = ?", [.text(entity), .text(id)])
            .first.map(cachedRow)
    }

    func cachedRows(entity: String) throws -> [CachedRow] {
        try connection.rows("SELECT * FROM entity_cache WHERE entity = ? ORDER BY id", [.text(entity)]).map(cachedRow)
    }

    func clearCache() throws {
        try connection.run("DELETE FROM entity_cache")
    }

    func cacheBytes() throws -> Int64 {
        try connection.rows("SELECT COALESCE(SUM(LENGTH(CAST(data AS BLOB))), 0) AS bytes FROM entity_cache")
            .first?.integer("bytes") ?? 0
    }

    private func cachedRow(_ row: SQLRow) throws -> CachedRow {
        CachedRow(
            entity: try row.required("entity"),
            id: try row.required("id"),
            rev: try row.requiredInteger("rev"),
            data: try row.required("data")
        )
    }

    // MARK: mutation_outbox

    @discardableResult
    func addOutbox(
        mutationID: String, op: String, entity: String, entityID: String, body: String, state: TransferState,
        result: String? = nil, answeredAtMs: Int64? = nil, retries: Int64 = 0
    ) throws -> Int64 {
        try connection.run(
            """
            INSERT INTO mutation_outbox (mutation_id, op, entity, entity_id, body, state, result, answered_at_ms, retries)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            [
                .text(mutationID), .text(op), .text(entity), .text(entityID), .text(body), .text(state.column),
                result.map(SQLValue.text) ?? .null, answeredAtMs.map(SQLValue.integer) ?? .null, .integer(retries),
            ]
        )
        return connection.lastInsertRowID
    }

    func outbox(mutationID: String) throws -> OutboxRow? {
        try connection.rows("SELECT * FROM mutation_outbox WHERE mutation_id = ?", [.text(mutationID)])
            .first.map(outboxRow)
    }

    func outbox(seq: Int64) throws -> OutboxRow? {
        try connection.rows("SELECT * FROM mutation_outbox WHERE seq = ?", [.integer(seq)]).first.map(outboxRow)
    }

    /// The last row of op made for entity's row entityID before seq, whatever its state.
    func lastOutbox(op: String, entity: String, entityID: String, before seq: Int64) throws -> OutboxRow? {
        try connection.rows(
            "SELECT * FROM mutation_outbox WHERE op = ? AND entity = ? AND entity_id = ? AND seq < ? ORDER BY seq DESC LIMIT 1",
            [.text(op), .text(entity), .text(entityID), .integer(seq)]
        ).first.map(outboxRow)
    }

    /// Whether a row between seqs low and high, neither counted, is of op or made for entity's row entityID.
    func outboxBetween(_ low: Int64, _ high: Int64, op: String, orEntity entity: String, entityID: String) throws -> Bool {
        try !connection.rows(
            "SELECT seq FROM mutation_outbox WHERE seq > ? AND seq < ? AND (op = ? OR (entity = ? AND entity_id = ?)) LIMIT 1",
            [.integer(low), .integer(high), .text(op), .text(entity), .text(entityID)]
        ).isEmpty
    }

    /// The last row made for entity's row entityID, whatever its state.
    func lastOutbox(entity: String, entityID: String) throws -> OutboxRow? {
        try connection.rows(
            "SELECT * FROM mutation_outbox WHERE entity = ? AND entity_id = ? ORDER BY seq DESC LIMIT 1",
            [.text(entity), .text(entityID)]
        ).first.map(outboxRow)
    }

    func pending(max: Int) throws -> [OutboxRow] {
        try connection.rows(
            "SELECT * FROM mutation_outbox WHERE state = 'pending' ORDER BY seq LIMIT ?", [.integer(Int64(max))]
        ).map(outboxRow)
    }

    func move(seq: Int64, to state: TransferState) throws {
        try connection.run("UPDATE mutation_outbox SET state = ? WHERE seq = ?", [.text(state.column), .integer(seq)])
    }

    /// Ends the sending on an answer the Hub decided now: the retention starts again.
    func decided(seq: Int64, to state: TransferState, result: String, nowMs: Int64) throws {
        try connection.run(
            "UPDATE mutation_outbox SET state = ?, result = ?, answered_at_ms = ? WHERE seq = ?",
            [.text(state.column), .text(result), .integer(nowMs), .integer(seq)]
        )
    }

    /// Ends the sending on a duplicate, a decision the Hub made before: the retention starts only if no answer came yet.
    func remembered(seq: Int64, to state: TransferState, result: String, nowMs: Int64) throws {
        try connection.run(
            """
            UPDATE mutation_outbox SET state = ?, result = ?, answered_at_ms = COALESCE(answered_at_ms, ?)
            WHERE seq = ?
            """,
            [.text(state.column), .text(result), .integer(nowMs), .integer(seq)]
        )
    }

    func setAnswered(seq: Int64, at ms: Int64) throws {
        try connection.run("UPDATE mutation_outbox SET answered_at_ms = ? WHERE seq = ?", [.integer(ms), .integer(seq)])
    }

    func end(seq: Int64, to state: TransferState, result: String) throws {
        try connection.run(
            "UPDATE mutation_outbox SET state = ?, result = ? WHERE seq = ?",
            [.text(state.column), .text(result), .integer(seq)]
        )
    }

    func retried(seq: Int64, to state: TransferState, retries: Int64) throws {
        try connection.run(
            "UPDATE mutation_outbox SET state = ?, retries = ? WHERE seq = ?",
            [.text(state.column), .integer(retries), .integer(seq)]
        )
    }

    /// Another Mutation in the row's place, as one never answered; that a Hub took the one before stays (answered_at_ms).
    func replaceOutbox(seq: Int64, mutationID: String, body: String, state: TransferState) throws {
        try connection.run(
            "UPDATE mutation_outbox SET mutation_id = ?, body = ?, state = ?, result = NULL, retries = 0 WHERE seq = ?",
            [.text(mutationID), .text(body), .text(state.column), .integer(seq)]
        )
    }

    /// The row's Mutation under another mutation_id, as one never answered; answeredAtMs only says that a Hub took it.
    func sendAgain(seq: Int64, mutationID: String, body: String, state: TransferState, answeredAtMs: Int64?) throws {
        try connection.run(
            """
            UPDATE mutation_outbox SET mutation_id = ?, body = ?, state = ?, result = NULL, answered_at_ms = ?, retries = 0
            WHERE seq = ?
            """,
            [
                .text(mutationID), .text(body), .text(state.column), answeredAtMs.map(SQLValue.integer) ?? .null, .integer(seq),
            ]
        )
    }

    /// The rows the clauses of tail choose, in the order it gives.
    func outboxRows(_ tail: String, _ arguments: [SQLValue]) throws -> [OutboxRow] {
        try connection.rows("SELECT * FROM mutation_outbox \(tail)", arguments).map(outboxRow)
    }

    /// Every row of entity, whatever its state.
    func outboxRows(entity: String) throws -> [OutboxRow] {
        try outboxRows("WHERE entity = ? ORDER BY seq", [.text(entity)])
    }

    /// Every row made for entity's row entityID, whatever its state.
    func outboxRows(entity: String, entityID: String) throws -> [OutboxRow] {
        try outboxRows("WHERE entity = ? AND entity_id = ? ORDER BY seq", [.text(entity), .text(entityID)])
    }

    func outboxRows(in states: [TransferState], entity: String) throws -> [OutboxRow] {
        try outboxRows("WHERE entity = ? AND state IN (\(placeholders(states.count))) ORDER BY seq", [.text(entity)] + columns(states))
    }

    func outboxRows(in states: [TransferState]) throws -> [OutboxRow] {
        try connection.rows(
            "SELECT * FROM mutation_outbox WHERE state IN (\(placeholders(states.count))) ORDER BY seq",
            columns(states)
        ).map(outboxRow)
    }

    func count(in states: [TransferState]) throws -> Int64 {
        try connection.rows(
            "SELECT COUNT(*) AS n FROM mutation_outbox WHERE state IN (\(placeholders(states.count)))", columns(states)
        ).first?.integer("n") ?? 0
    }

    /// Sends a Mutation again as if never answered.
    func requeue(seq: Int64, to state: TransferState) throws {
        try connection.run(
            "UPDATE mutation_outbox SET state = ?, result = \(resultWithoutAnswer), retries = 0 WHERE seq = ?",
            [.text(state.column), .integer(seq)]
        )
    }

    func removeOutbox(seq: Int64) throws {
        try connection.run("DELETE FROM mutation_outbox WHERE seq = ?", [.integer(seq)])
    }

    /// Removes the capture.commit of a Capture whose originals are gone from this device (MULTI-DEVICE §3.3).
    func removeCommits(captureID: String) throws {
        try connection.run(
            "DELETE FROM mutation_outbox WHERE op = 'capture.commit' AND entity = 'capture' AND entity_id = ?", [.text(captureID)]
        )
    }

    /// Forgets what the rows learned from a Hub's answers, but for a capture.commit still to send that a Hub took it
    /// before (#218 decision 7).
    func forgetAnswers() throws {
        try connection.run(
            """
            UPDATE mutation_outbox SET retries = 0, answered_at_ms =
                CASE WHEN op = 'capture.commit' AND state IN ('held', 'pending') THEN answered_at_ms END
            """
        )
    }

    func removeExceptCommits(in states: [TransferState]) throws {
        try connection.run(
            "DELETE FROM mutation_outbox WHERE state IN (\(placeholders(states.count))) AND op <> 'capture.commit'",
            columns(states)
        )
    }

    /// Removes each refused create whose row's last Mutation is a delete in one of the states deletes: the delete is
    /// forgotten in time and the refused create is not, which would then make again what the user deleted (#256). One
    /// restored since stays, as it holds the only copy. Android's removeRefusedCreatesOfDeleted.
    func forgetRefusedCreatesDeletedSince(_ deletes: [TransferState] = TransferState.allCases) throws {
        try connection.run(
            """
            DELETE FROM mutation_outbox WHERE op = 'create' AND state = 'rejected' AND 'delete' = (
                SELECT CASE WHEN since.state IN (\(placeholders(deletes.count))) THEN since.op END FROM mutation_outbox since
                WHERE since.entity = mutation_outbox.entity AND since.entity_id = mutation_outbox.entity_id
                ORDER BY since.seq DESC LIMIT 1
            )
            """,
            columns(deletes)
        )
    }

    func forget(answeredBefore beforeMs: Int64) throws -> Int {
        try connection.run(
            "DELETE FROM mutation_outbox WHERE state = 'settled' AND op <> 'capture.commit' AND answered_at_ms < ?",
            [.integer(beforeMs)]
        )
    }

    func overlay(entity: String, entityID: String) throws -> [OutboxRow] {
        try connection.rows(
            """
            SELECT * FROM mutation_outbox WHERE entity = ? AND entity_id = ?
                AND state IN (\(placeholders(overlaidStates.count)))
            ORDER BY seq
            """,
            [.text(entity), .text(entityID)] + columns(overlaidStates)
        ).map(outboxRow)
    }

    /// The outbox rows laid over an entity's cache rows, in the order they were made.
    func overlays(entity: String) throws -> [OutboxRow] {
        try connection.rows(
            """
            SELECT * FROM mutation_outbox WHERE entity = ? AND state IN (\(placeholders(overlaidStates.count)))
            ORDER BY seq
            """,
            [.text(entity)] + columns(overlaidStates)
        ).map(outboxRow)
    }

    private func outboxRow(_ row: SQLRow) throws -> OutboxRow {
        OutboxRow(
            seq: try row.requiredInteger("seq"),
            mutationID: try row.required("mutation_id"),
            op: try row.required("op"),
            entity: try row.required("entity"),
            entityID: try row.required("entity_id"),
            body: try row.required("body"),
            state: try row.required("state"),
            result: row.text("result"),
            answeredAtMs: row.integer("answered_at_ms"),
            retries: try row.requiredInteger("retries")
        )
    }

    // MARK: blob_transfer

    func addBlobIfAbsent(sha256: String, size: Int64, state: TransferState) throws {
        try connection.run(
            "INSERT OR IGNORE INTO blob_transfer (sha256, size, state) VALUES (?, ?, ?)",
            [.text(sha256), .integer(size), .text(state.column)]
        )
    }

    func blob(sha256: String) throws -> BlobRow? {
        try connection.rows("SELECT * FROM blob_transfer WHERE sha256 = ?", [.text(sha256)]).first.map(blobRow)
    }

    func moveBlob(sha256: String, to state: TransferState) throws {
        try connection.run("UPDATE blob_transfer SET state = ? WHERE sha256 = ?", [.text(state.column), .text(sha256)])
    }

    func removeBlob(sha256: String) throws {
        try connection.run("DELETE FROM blob_transfer WHERE sha256 = ?", [.text(sha256)])
    }

    func unstoredBlobs() throws -> [BlobRow] {
        try connection.rows("SELECT * FROM blob_transfer WHERE state <> 'stored' ORDER BY rowid").map(blobRow)
    }

    /// The Blobs with a transfer row that no Capture here holds.
    func blobsOfNoCapture() throws -> Set<String> {
        Set(
            try connection.rows("SELECT sha256 FROM blob_transfer EXCEPT SELECT sha256 FROM local_attachment")
                .map { try $0.required("sha256") }
        )
    }

    func blobBytes() throws -> Int64 {
        try connection.rows("SELECT COALESCE(SUM(size), 0) AS bytes FROM blob_transfer").first?.integer("bytes") ?? 0
    }

    private func blobRow(_ row: SQLRow) throws -> BlobRow {
        BlobRow(sha256: try row.required("sha256"), size: try row.requiredInteger("size"), state: try row.required("state"))
    }

    // MARK: local_capture, local_attachment

    func addCapture(_ capture: LocalCapture) throws {
        try connection.run(
            "INSERT INTO local_capture (id, seal, draft) VALUES (?, ?, ?)",
            [.text(capture.id), .text(capture.seal), .text(capture.draft)]
        )
    }

    func capture(id: String) throws -> LocalCapture? {
        try connection.rows("SELECT * FROM local_capture WHERE id = ?", [.text(id)]).first.map { row in
            LocalCapture(id: try row.required("id"), seal: try row.required("seal"), draft: try row.required("draft"))
        }
    }

    func setSeal(captureID: String, seal: String) throws {
        try connection.run("UPDATE local_capture SET seal = ? WHERE id = ?", [.text(seal), .text(captureID)])
    }

    func removeCapture(id: String) throws {
        try connection.run("DELETE FROM local_capture WHERE id = ?", [.text(id)])
    }

    func addAttachment(_ attachment: LocalAttachment) throws {
        try connection.run(
            "INSERT INTO local_attachment (id, capture_id, position, sha256, body) VALUES (?, ?, ?, ?, ?)",
            [
                .text(attachment.id), .text(attachment.captureID), .integer(attachment.position),
                .text(attachment.sha256), .text(attachment.body),
            ]
        )
    }

    func attachments(captureID: String) throws -> [LocalAttachment] {
        try connection.rows(
            "SELECT * FROM local_attachment WHERE capture_id = ? ORDER BY position", [.text(captureID)]
        ).map { row in
            LocalAttachment(
                id: try row.required("id"),
                captureID: try row.required("capture_id"),
                position: try row.requiredInteger("position"),
                sha256: try row.required("sha256"),
                body: try row.required("body")
            )
        }
    }

    func removeAttachments(captureID: String, sha256: String) throws {
        try connection.run(
            "DELETE FROM local_attachment WHERE capture_id = ? AND sha256 = ?", [.text(captureID), .text(sha256)]
        )
    }

    func attachmentCount(captureID: String) throws -> Int64 {
        try connection.rows(
            "SELECT COUNT(*) AS n FROM local_attachment WHERE capture_id = ?", [.text(captureID)]
        ).first?.integer("n") ?? 0
    }

    /// The latest limit local Captures, newest first, with what their transfer is read from (Android's CaptureSummary).
    func recentCaptures(limit: Int) throws -> [CaptureSummary] {
        try connection.rows(
            """
            SELECT c.id AS id, c.draft AS draft,
                (SELECT o.state FROM mutation_outbox o WHERE o.entity = 'capture' AND o.entity_id = c.id
                    ORDER BY o.seq DESC LIMIT 1) AS commit_state,
                (SELECT COUNT(*) FROM local_attachment a JOIN blob_transfer b ON b.sha256 = a.sha256
                    WHERE a.capture_id = c.id AND b.state = 'retry_wait') AS retrying,
                (SELECT COUNT(*) FROM local_attachment a JOIN blob_transfer b ON b.sha256 = a.sha256
                    WHERE a.capture_id = c.id AND b.state = 'uploading') AS uploading,
                (SELECT COUNT(*) FROM local_attachment a WHERE a.capture_id = c.id) AS files,
                (SELECT a.body FROM local_attachment a WHERE a.capture_id = c.id ORDER BY a.position LIMIT 1) AS first_file
            FROM local_capture c ORDER BY c.rowid DESC LIMIT ?
            """,
            [.integer(Int64(limit))]
        ).map { row in
            CaptureSummary(
                id: try row.required("id"), draft: try row.required("draft"), commitState: row.text("commit_state"),
                retrying: try row.requiredInteger("retrying"), uploading: try row.requiredInteger("uploading"),
                files: try row.requiredInteger("files"), firstFile: row.text("first_file")
            )
        }
    }

    /// Whether a local Capture holds a file of sha256, or handwriting here is made of it or needs it (inkBlobs).
    func attachmentNames(sha256: String, waiting: Set<String>) throws -> Bool {
        let held = try connection.rows(
            "SELECT EXISTS (SELECT 1 FROM local_attachment WHERE sha256 = ?) AS named", [.text(sha256)]
        ).first?.integer("named") == 1
        return try held || inkNames(sha256: sha256, waiting: waiting)
    }

    /// Whether a local Capture other than captureID holds a file of sha256. One whose file the Hub purged does not: the next
    /// cleanup takes it.
    func attachmentNames(sha256: String, besides captureID: String) throws -> Bool {
        try keptAttachments(of: sha256).contains { $0.captureID != captureID && $0.standing != .purged }
    }

    /// Every Attachment made here, or those of sha256.
    func keptAttachments(of sha256: String? = nil) throws -> [KeptAttachment] {
        try connection.rows(
            """
            SELECT a.sha256 AS sha256, a.capture_id AS capture_id,
                (SELECT o.state FROM mutation_outbox o WHERE o.op = 'capture.commit' AND o.entity = 'capture'
                    AND o.entity_id = a.capture_id ORDER BY o.seq DESC LIMIT 1) AS commit_state,
                EXISTS (SELECT 1 FROM entity_cache e WHERE e.entity = 'capture' AND e.id = a.capture_id) AS capture_cached,
                (SELECT e.data FROM entity_cache e WHERE e.entity = 'attachment' AND e.id = a.id) AS feed_row
            FROM local_attachment a WHERE ?1 IS NULL OR a.sha256 = ?1
            """,
            [sha256.map(SQLValue.text) ?? .null]
        ).map { row in
            KeptAttachment(
                sha256: try row.required("sha256"), captureID: try row.required("capture_id"),
                commitState: row.text("commit_state").flatMap(TransferState.init(rawValue:)),
                captureCached: row.integer("capture_cached") == 1, feedRow: row.text("feed_row")
            )
        }
    }

    /// The sha256 of every Blob a row names, or handwriting that waits (inkBlobs).
    func namedBlobs(waiting: Set<String>) throws -> Set<String> {
        let rows = Set(
            try connection.rows("SELECT sha256 FROM local_attachment UNION SELECT sha256 FROM blob_transfer")
                .map { try $0.required("sha256") }
        )
        return try rows.union(inkBlobs(waiting: waiting))
    }

    /// Whether a Capture still open, or whose capture.commit is held or pending, has a Blob of sha256, or a layer.save held
    /// or pending names it.
    func stillNeed(sha256: String) throws -> Bool {
        try captureStillNeeds(sha256: sha256) || inkStillNeeds(sha256: sha256)
    }

    func captureStillNeeds(sha256: String) throws -> Bool {
        try connection.rows(
            """
            SELECT EXISTS (
                SELECT 1 FROM local_attachment a JOIN local_capture c ON c.id = a.capture_id
                WHERE a.sha256 = ? AND (c.seal = 'open' OR EXISTS (
                    SELECT 1 FROM mutation_outbox o
                    WHERE o.entity = 'capture' AND o.entity_id = c.id AND o.state IN ('held', 'pending')
                ))
            ) AS needed
            """,
            [.text(sha256)]
        ).first?.integer("needed") == 1
    }

    /// Captures the Hub has not acknowledged and still may: open, or whose capture.commit is held or pending.
    func unacknowledged() throws -> Int64 {
        try connection.rows(
            """
            SELECT COUNT(*) AS n FROM local_capture c WHERE c.seal = 'open' OR EXISTS (
                SELECT 1 FROM mutation_outbox o
                WHERE o.entity = 'capture' AND o.entity_id = c.id AND o.state IN ('held', 'pending')
            )
            """
        ).first?.integer("n") ?? 0
    }

    // MARK: review (Android's REVIEW_LAYERS, reaches, holding, rowsIn)

    /// The cached rows the Inbox reads: Suggestions, Captures, Attachments, Relations, and the Artifacts that may be web
    /// snapshots or extractions.
    func reviewCached() throws -> [CachedRow] {
        try connection.rows(
            """
            SELECT * FROM entity_cache WHERE entity IN ('suggestion', 'capture', 'attachment', 'relation')
                OR (entity = 'artifact' AND (instr(data, '"web_snapshot"') > 0 OR instr(data, '"extraction"') > 0))
            """
        ).map(cachedRow)
    }

    /// The outbox rows the Inbox reads: every decision on a Suggestion, and the unfinished creates of Relations.
    func reviewOutbox() throws -> [OutboxRow] {
        try connection.rows(
            """
            SELECT * FROM mutation_outbox WHERE entity = 'suggestion'
                OR (entity = 'relation' AND state IN (\(placeholders(overlaidStates.count))))
            ORDER BY seq
            """,
            columns(overlaidStates)
        ).map(outboxRow)
    }

    /// Whether a cached Relation, or one this device's unfinished create makes, has anchor at either end. A Relation's
    /// id is from|type|to, and neither end holds | (relation/relation.json id), so its ends are read from the id.
    func reaches(_ anchor: String) throws -> Bool {
        try connection.rows(
            """
            SELECT EXISTS (
                SELECT 1 FROM entity_cache WHERE entity = 'relation'
                    AND (substr(id, 1, length(?1) + 1) = ?1 || '|' OR substr(id, -length(?1) - 1) = '|' || ?1)
                UNION ALL
                SELECT 1 FROM mutation_outbox WHERE entity = 'relation' AND op = 'create'
                    AND state IN ('held', 'pending', 'acked', 'pulling')
                    AND (substr(entity_id, 1, length(?1) + 1) = ?1 || '|' OR substr(entity_id, -length(?1) - 1) = '|' || ?1)
            ) AS reached
            """,
            [.text(anchor)]
        ).first?.integer("reached") == 1
    }

    /// The cached rows of entity whose JSON holds text somewhere: a narrowing a caller checks on the decoded rows.
    func cached(entity: String, holding text: String) throws -> [CachedRow] {
        try connection.rows("SELECT * FROM entity_cache WHERE entity = ? AND instr(data, ?) > 0", [.text(entity), .text(text)])
            .map(cachedRow)
    }

    /// The cached rows of entity among ids, at most 500 ids a query, under SQLite's least limit of bound variables.
    func cached(entity: String, ids: [String]) throws -> [CachedRow] {
        var rows: [CachedRow] = []
        var rest = ids[...]
        while !rest.isEmpty {
            let chunk = rest.prefix(500)
            rest = rest.dropFirst(chunk.count)
            rows += try connection.rows(
                "SELECT * FROM entity_cache WHERE entity = ? AND id IN (\(placeholders(chunk.count)))",
                [.text(entity)] + chunk.map { .text($0) }
            ).map(cachedRow)
        }
        return rows
    }
}
