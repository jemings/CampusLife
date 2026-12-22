import Foundation
import Wire

/// Drops the local copies of originals the Hub holds (D14), by the rules of Android's data/LocalCleanup.kt. A copy is
/// kept per sha256 and goes only when every Attachment of it qualifies. Nothing the Hub has not acknowledged goes,
/// whatever the settings.
///
/// A Capture whose every copy is gone goes too, with its capture.commit, which is kept only as long as its originals are
/// (MULTI-DEVICE §3.3); one that holds no file, such as a URL, keeps its commit.
///
/// Each call holds gate from the first row it reads to the last file it deletes. A Capture puts its files in place and
/// writes the rows naming them in one hold of the same gate, so no call sees the one without the other (#136).
public final class LocalCleanup: @unchecked Sendable {
    /// What the user's "공간 확보" would drop: copies, named by sha256, which bound what free drops, of bytes in all. The
    /// user is warned of those in notBackedUp, which have an Attachment the Hub has not put in a backup yet ("노트북에만
    /// 있음"), and of those in previousHubOnly, which have one only the previous Hub acknowledged, whose backup this device
    /// cannot know of.
    public struct Plan: Sendable, Hashable {
        public let copies: Set<String>
        public let bytes: Int64
        public let notBackedUp: Set<String>
        public let previousHubOnly: Set<String>

        public init(copies: Set<String>, bytes: Int64, notBackedUp: Set<String>, previousHubOnly: Set<String>) {
            self.copies = copies
            self.bytes = bytes
            self.notBackedUp = notBackedUp
            self.previousHubOnly = previousHubOnly
        }
    }

    /// The copies a call deleted, and those whose file could not be deleted: their rows are gone all the same, and a
    /// later call deletes the file.
    public struct Dropped: Sendable, Hashable {
        public let deleted: Set<String>
        public let left: [BlobFileFailure]

        public init(deleted: Set<String>, left: [BlobFileFailure]) {
            self.deleted = deleted
            self.left = left
        }
    }

    private let db: StoreDatabase
    private let files: BlobFiles
    private let gate: any StoreGate
    private let now: () -> Instant
    private let retentionDays: () -> Int

    /// gate: what CaptureOutbox writes its Captures under.
    public init(
        db: StoreDatabase, files: BlobFiles, gate: any StoreGate, now: @escaping () -> Instant, retentionDays: @escaping () -> Int
    ) {
        self.db = db
        self.files = files
        self.gate = gate
        self.now = now
        self.retentionDays = retentionDays
    }

    /// Drops each copy whose every Attachment is committed, in a Hub backup, and was backed up retentionDays ago or more.
    /// A commit the previous Hub answered never qualifies here (D25).
    @discardableResult
    public func auto() throws -> Dropped {
        let latestBackup = now().millisecondsSinceEpoch - Int64(retentionDays()) * 86_400_000
        return try drop { attachment in
            guard attachment.isCommitted, let backedUpAt = attachment.backedUpAt else { return false }
            return backedUpAt.millisecondsSinceEpoch <= latestBackup
        }
    }

    public func plan() throws -> Plan {
        try gate.betweenPasses {
            let chosen = try copies(where: Self.freeable)
            return Plan(
                copies: Set(chosen.keys),
                bytes: chosen.keys.reduce(0) { $0 + files.size($1) },
                notBackedUp: Self.copies(in: chosen) { $0.isCommitted && $0.backedUpAt == nil },
                previousHubOnly: Self.copies(in: chosen) { $0.commitState == .previousHub }
            )
        }
    }

    private static func copies(in chosen: [String: [KeptAttachment]], having one: (KeptAttachment) -> Bool) -> Set<String> {
        Set(chosen.filter { $0.value.contains(where: one) }.keys)
    }

    /// The user's "공간 확보", after the warnings of plan: drops the copies plan named whose every Attachment is still
    /// committed. A copy that came to qualify after the user was warned stays until they are asked again.
    @discardableResult
    public func free(_ plan: Plan) throws -> Dropped {
        try drop { plan.copies.contains($0.sha256) && Self.freeable($0) }
    }

    /// Deletes the copies no row names, as a process that died, or a delete that failed, leaves them; those a lost
    /// database named stay (BlobFiles.keepUnnamed).
    @discardableResult
    public func sweepUnnamed() throws -> Dropped {
        try gate.betweenPasses {
            let named = try db.namedBlobs().union(files.keptUnnamed())
            return delete(try files.stored().subtracting(named))
        }
    }

    /// Committed to this Hub, or to the previous one (D25).
    private static func freeable(_ attachment: KeptAttachment) -> Bool {
        attachment.isCommitted || attachment.commitState == .previousHub
    }

    /// The copies here whose every Attachment qualifies, by sha256.
    private func copies(where qualifies: (KeptAttachment) -> Bool) throws -> [String: [KeptAttachment]] {
        Dictionary(grouping: try db.keptAttachments(), by: \.sha256).filter { sha256, attachments in
            files.has(sha256) && attachments.allSatisfy(qualifies)
        }
    }

    /// Forgets the chosen copies, and the Captures left with none, in one transaction, then deletes the files: a process
    /// that dies between leaves a file for a later call, never a Blob row whose file is gone. A Capture that stays, as
    /// another copy of it does, keeps its Attachment of a copy that went.
    private func drop(_ qualifies: (KeptAttachment) -> Bool) throws -> Dropped {
        try gate.betweenPasses {
            let forgotten = try db.inTransaction { () throws -> Set<String> in
                let chosen = try copies(where: qualifies)
                for sha256 in chosen.keys {
                    try db.removeBlob(sha256: sha256)
                }
                for captureID in Set(chosen.values.joined().map(\.captureID)) {
                    let held = try db.attachments(captureID: captureID).map(\.sha256)
                    guard held.allSatisfy({ chosen[$0] != nil || !files.has($0) }) else { continue }
                    try db.removeCommits(captureID: captureID)
                    try db.removeCapture(id: captureID)
                }
                return Set(chosen.keys)
            }
            return delete(forgotten)
        }
    }

    private func delete(_ copies: Set<String>) -> Dropped {
        var deleted: Set<String> = []
        var left: [BlobFileFailure] = []
        for sha256 in copies.sorted() {
            do {
                try files.drop(sha256)
                deleted.insert(sha256)
            } catch {
                left.append(error as? BlobFileFailure ?? BlobFileFailure(sha256: sha256, reason: "\(error)"))
            }
        }
        return Dropped(deleted: deleted, left: left)
    }
}

extension KeptAttachment {
    private struct FeedRow: Decodable {
        let backedUpAt: Instant?

        enum CodingKeys: String, CodingKey {
            case backedUpAt = "backed_up_at"
        }
    }

    /// The Hub this device syncs with acknowledged the Capture.
    var isCommitted: Bool {
        commitState.map(keptAsSentStates.contains) ?? false
    }

    /// When the Hub put the Attachment in a backup; nil before that, before its feed row came, and when the row does not
    /// read.
    var backedUpAt: Instant? {
        feedRow.flatMap { try? jsonValue(FeedRow.self, from: $0) }?.backedUpAt
    }
}
