import Foundation
import Wire

/// Drops the local copies of originals the Hub holds (D14), and of those it purged (#218), by the rules of Android's
/// data/LocalCleanup.kt. A copy is kept per sha256 and goes only when every Attachment of it lets it go
/// (KeptAttachment.Standing). Nothing the Hub has not acknowledged goes, whatever the settings.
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

    /// Drops each copy whose every Attachment is purged, or in a Hub backup since retentionDays ago or more; one whose
    /// Attachments are all purged goes at once.
    @discardableResult
    public func auto() throws -> Dropped {
        let latestBackup = now().millisecondsSinceEpoch - Int64(retentionDays()) * 86_400_000
        return try drop { attachment in
            switch attachment.standing {
            case .purged: true
            case .backedUp(let at): at.millisecondsSinceEpoch <= latestBackup
            case .notBackedUp, .previousHubOnly, .unsent: false
            }
        }
    }

    public func plan() throws -> Plan {
        try gate.betweenPasses {
            let chosen = try copies { $0.standing != .unsent }
            func having(_ warned: KeptAttachment.Standing) -> Set<String> {
                Set(chosen.filter { $0.value.contains { $0.standing == warned } }.keys)
            }
            return Plan(
                copies: Set(chosen.keys),
                bytes: chosen.keys.reduce(0) { $0 + files.size($1) },
                notBackedUp: having(.notBackedUp),
                previousHubOnly: having(.previousHubOnly)
            )
        }
    }

    /// The user's "공간 확보", after the warnings of plan: drops the copies plan named, each only under the warnings it
    /// gave of that copy. One whose case changed since, or that came to qualify, stays until they are asked again.
    @discardableResult
    public func free(_ plan: Plan) throws -> Dropped {
        try drop { attachment in
            let sha256 = attachment.sha256
            guard plan.copies.contains(sha256) else { return false }
            switch attachment.standing {
            case .unsent: return false
            case .previousHubOnly: return plan.previousHubOnly.contains(sha256)
            case .notBackedUp: return plan.notBackedUp.contains(sha256)
            case .backedUp, .purged: return true
            }
        }
    }

    /// How many files sweepUnnamed deletes while nothing can be written.
    static let sweptAtOnce = 100

    /// Deletes the copies no row names, as a process that died, or a delete that failed, leaves them; those a lost
    /// database named stay (BlobFiles.keepUnnamed). No row changes while the store is held, so of what was found unnamed
    /// only the handwriting written since is asked for again, before each part goes.
    @discardableResult
    public func sweepUnnamed() throws -> Dropped {
        try gate.betweenPasses {
            let named = try db.namedBlobs(waiting: files.written.targets()).union(files.keptUnnamed())
            let unnamed = try files.stored().subtracting(named).sorted()
            var deleted: Set<String> = []
            var left: [BlobFileFailure] = []
            for start in stride(from: 0, to: unnamed.count, by: Self.sweptAtOnce) {
                let part = Set(unnamed[start..<min(start + Self.sweptAtOnce, unnamed.count)])
                let dropped = try files.written.locked { delete(part.subtracting(try files.written.targets())) }
                deleted.formUnion(dropped.deleted)
                left += dropped.left
            }
            return Dropped(deleted: deleted, left: left)
        }
    }

    /// The copies here whose every Attachment qualifies, by sha256. The PDF that a layer.save needs, or that handwriting
    /// not queued yet is on, is none of them: a restored Hub may ask for it, and refused handwriting is drawn on it (#17).
    private func copies(where qualifies: (KeptAttachment) -> Bool) throws -> [String: [KeptAttachment]] {
        let ink = try db.inkBlobs(waiting: files.written.targets())
        return Dictionary(grouping: try db.keptAttachments(), by: \.sha256).filter { sha256, attachments in
            files.has(sha256) && !ink.contains(sha256) && attachments.allSatisfy(qualifies)
        }
    }

    /// Forgets the chosen copies, and the Captures left with none, in one transaction, then deletes the files: a process
    /// that dies between leaves a file for a later call, never a Blob row whose file is gone. A Capture that stays, as
    /// another copy of it does, keeps its Attachment of a copy that went.
    private func drop(_ qualifies: (KeptAttachment) -> Bool) throws -> Dropped {
        try gate.betweenPasses {
            try files.written.locked {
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
    /// What one Attachment says of its copy, read from the rows each time and kept nowhere (#218).
    enum Standing: Hashable {
        /// The Hub has not acknowledged it: the copy stays.
        case unsent
        /// Only the previous Hub acknowledged it: only the user drops the copy (D25).
        case previousHubOnly
        /// The Hub acknowledged it, and this device knows of no backup of it: only the user drops the copy.
        case notBackedUp
        case backedUp(Instant)
        /// The Hub purged it, so it keeps no copy: the others of the same bytes decide.
        case purged
    }

    var standing: Standing {
        guard let commitState else { return .unsent }
        if commitState == .previousHub { return .previousHubOnly }
        guard keptAsSentStates.contains(commitState) else { return .unsent }
        if isPurged { return .purged }
        return backedUpAt.map(Standing.backedUp) ?? .notBackedUp
    }

    /// Whether the Hub purged the Attachment: a pull that began after the Hub acknowledged its Capture ended (settled),
    /// and brought the Capture but left no row of the Attachment, which only a purge takes from the feed.
    private var isPurged: Bool {
        commitState == .settled && captureCached && feedRow == nil
    }

    private struct FeedRow: Decodable {
        let backedUpAt: Instant?

        enum CodingKeys: String, CodingKey {
            case backedUpAt = "backed_up_at"
        }
    }

    /// When the Hub put the Attachment in a backup; nil before that, before its feed row came, and when the row does not
    /// read.
    private var backedUpAt: Instant? {
        feedRow.flatMap { try? jsonValue(FeedRow.self, from: $0) }?.backedUpAt
    }
}
