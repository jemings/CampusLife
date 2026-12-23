import Foundation
import Wire

/// How a sync pass ended; the same outcomes as Android's sync/SyncEngine.kt.
public enum SyncOutcome: Sendable, Hashable {
    /// Uploaded what it could, pushed and pulled. largeWaiting: Blobs over the large size wait for a network that is
    /// not expensive; deferred: Blobs wait for the Hub's space or for a read of their copy to work.
    case synced(largeWaiting: Bool = false, deferred: Bool = false)
    /// No Hub to sync with yet.
    case notPaired
    /// No answer from the Hub: try again later.
    case hubNotReached
    /// The Hub answered with an error this client cannot act on now: try again later.
    case hubFailed
    /// The Hub has not seen this Device for its dormant period; it syncs again once approved on the Hub (D23).
    case dormant
    /// The Hub does not take the token: the next pass tries again, as with a newer token; pair again if it keeps
    /// refusing.
    case unauthorized
    /// The Device was revoked: pair again as a new Device.
    case revoked
    /// The answer came from a Hub other than the paired one; syncing stops (D3).
    case wrongHub
    /// The Hub no longer accepts this app's contract version: update the app.
    case contractTooOld
}

/// One device's sync with its Hub (D3, D7, D24): upload the Blobs the Hub lacks, push the Outbox, pull the changes
/// feed, report a heartbeat. Passes run one at a time, so the upload events of one Blob never interleave.
public final class SyncEngine: @unchecked Sendable {
    /// D7: a Blob over 50 MB goes only over a network that is not expensive, unless the user allows it on any.
    public static let largeBlobBytes: Int64 = 50_000_000

    private let store: SyncStore
    private let hub: HubClient
    private let sender: any ChunkSender
    private let appVersion: String
    private let largeBlobBytes: Int64
    private let now: () -> Instant
    private let passing = NSLock()

    public init(
        store: SyncStore, hub: HubClient, sender: any ChunkSender = ForegroundChunkSender(), appVersion: String,
        largeBlobBytes: Int64 = SyncEngine.largeBlobBytes, now: @escaping () -> Instant
    ) {
        self.store = store
        self.hub = hub
        self.sender = sender
        self.appVersion = appVersion
        self.largeBlobBytes = largeBlobBytes
        self.now = now
    }

    /// allowLarge: the network is not expensive, or the user lets large Blobs go over any network. An outcome only
    /// the user can mend is kept, and later passes answer with it without asking the Hub until SyncStore.resume. A
    /// kept reason this app does not write, as contract_too_old under another contract version, is dropped instead.
    /// A failure of the store itself is thrown. stopping is asked before each page of the pull: once it says so, the
    /// pass ends as a Hub not reached, so a pass the system woke the app for ends before its time runs out (#16 PR6 P6).
    /// An outcome only the user can mend leaves no chunk task going (P7).
    public func run(allowLarge: Bool, stopping: @escaping () -> Bool = { false }) throws -> SyncOutcome {
        passing.lock()
        defer { passing.unlock() }
        try store.queueWrittenInk()
        if let stopped = try store.standing()?.stopped {
            if let kept = Self.stops.first(where: { $0.value == stopped })?.key {
                sender.sweep(keeping: [], for: hub)
                return kept
            }
            try store.resume()
        }
        let outcome: SyncOutcome
        do {
            outcome = try Pass(engine: self, allowLarge: allowLarge, stopping: stopping).run()
        } catch let stop as Stop {
            outcome = stop.outcome
        } catch let trouble as HubTrouble {
            switch trouble {
            case .notReached: outcome = .hubNotReached
            case .otherHub: outcome = .wrongHub
            case .unreadable: outcome = .hubFailed
            }
        }
        if let reason = Self.stops[outcome] {
            sender.sweep(keeping: [], for: hub)
            try store.stop(reason)
        }
        return outcome
    }

    private struct Stop: Error {
        let outcome: SyncOutcome
    }

    private struct EpochChanged: Error {
        let epoch: String
    }

    private enum Step {
        case moved, deferred, hubFull
    }

    private final class Pass {
        private let engine: SyncEngine
        private let allowLarge: Bool
        private let stopping: () -> Bool
        private var largeWaiting = false
        private var deferred = false
        private var lastError: String?
        /// The ops of handwriting this Hub does not apply; nil until the pass asked it.
        private var withheld: Set<String>?

        init(engine: SyncEngine, allowLarge: Bool, stopping: @escaping () -> Bool) {
            self.engine = engine
            self.allowLarge = allowLarge
            self.stopping = stopping
        }

        private var store: SyncStore { engine.store }
        private var hub: HubClient { engine.hub }

        /// A commit the Hub answers with missing_blobs sends its Blobs back to waiting (D3); they go up in the same pass.
        func run() throws -> SyncOutcome {
            try store.forgetSent()
            if let standing = try store.standing() {
                if standing.hubID != hub.hubID { return .wrongHub }
            } else {
                try knowHub()
            }
            engine.sender.sweep(keeping: try store.uploads().filter { $0.state == .uploading }, for: hub)
            for _ in 0..<SyncEngine.epochRounds {
                do {
                    try store.askAgainForPDFs()
                    try upload()
                    try push()
                    if try store.uploads().contains(where: { $0.state == .waiting }) {
                        try upload()
                        try push()
                    }
                    try pull()
                    try heartbeat()
                    return .synced(largeWaiting: largeWaiting, deferred: deferred)
                } catch let changed as EpochChanged {
                    try store.epochChanged(changed.epoch)
                }
            }
            return .hubFailed
        }

        private func knowHub() throws {
            let info = try orStop(try hub.hub())
            if info.hubID != hub.hubID { throw Stop(outcome: .wrongHub) }
            if info.minContractVersion > contractVersion { throw Stop(outcome: .contractTooOld) }
            if !isUUID(info.epoch) { throw Stop(outcome: .hubFailed) }
            try store.knowHub(hubID: info.hubID, epoch: info.epoch)
        }

        private func standing() throws -> SyncMeta {
            guard let standing = try store.standing() else { throw Stop(outcome: .hubFailed) }
            return standing
        }

        /// A Blob sent back to waiting, by a lost session or a copy found intact after a hash_mismatch, goes once more.
        private func upload() throws {
            var round = try store.uploads()
            for _ in 0..<SyncEngine.uploadRounds {
                var tried = Set<String>()
                for blob in round {
                    if blob.size > engine.largeBlobBytes && !allowLarge {
                        largeWaiting = true
                        continue
                    }
                    tried.insert(blob.sha256)
                    switch try upload(blob) {
                    case .moved:
                        break
                    case .deferred:
                        deferred = true
                    case .hubFull:
                        deferred = true
                        lastError = ErrorCode.hubStorageFull.rawValue
                        return
                    }
                }
                round = try store.uploads().filter { tried.contains($0.sha256) && $0.state == .waiting }
            }
        }

        private func upload(_ blob: SyncStore.Upload) throws -> Step {
            if !FileManager.default.fileExists(atPath: blob.file.path) {
                return try missingCopy(blob)
            }
            let session: UploadSession
            switch try hub.openUpload(sha256: blob.sha256, size: blob.size) {
            case .ok(.stored):
                return try moved(blob, .hubHasBlob)
            case .ok(.session(let opened)):
                session = opened
            case .refused(let refused):
                return try waits(blob, refused)
            }
            try store.onUpload(sha256: blob.sha256, event: .sessionOpened)
            let received = Set(session.received)
            var missing = SyncEngine.chunks(of: session.size, by: session.chunkSize).filter { !received.contains($0) }
            for _ in 0..<SyncEngine.finalizeRounds {
                switch try engine.sender.send(missing, of: blob, chunkSize: session.chunkSize, to: hub) {
                case .sent:
                    break
                case .inFlight:
                    return .moved
                case .copyGone:
                    return try copyLost(blob)
                case .copyUnreadable:
                    return try moved(blob, .deferred)
                case .refused(let put):
                    if put.status == 404 { return try moved(blob, .sessionLost) }
                    if put.code == .chunkMismatch { return try copyLost(blob) }
                    return try waits(blob, put)
                }
                switch try hub.finalize(sha256: blob.sha256, size: blob.size) {
                case .ok:
                    return try moved(blob, .hubHasBlob)
                case .refused(let finalized):
                    if finalized.code == .incomplete {
                        guard let next = SyncEngine.missingChunks(finalized, of: session) else {
                            return try waits(blob, finalized)
                        }
                        missing = next
                    } else if finalized.code == .hashMismatch {
                        return try copyLost(blob)
                    } else if finalized.status == 404 {
                        return try moved(blob, .sessionLost)
                    } else {
                        return try waits(blob, finalized)
                    }
                }
            }
            return try moved(blob, .sessionLost)
        }

        /// The copy is gone: another device may have uploaded the same bytes, so the Hub is asked first (D2).
        private func missingCopy(_ blob: SyncStore.Upload) throws -> Step {
            switch try hub.finalize(sha256: blob.sha256, size: blob.size) {
            case .ok:
                return try moved(blob, .hubHasBlob)
            case .refused(let finalized):
                if finalized.status == 404 || finalized.status == 409 { return try copyLost(blob) }
                return try waits(blob, finalized)
            }
        }

        /// The store hashes the copy again before it drops anything; a read or a delete of it that fails waits for
        /// later, and the pass goes on.
        private func copyLost(_ blob: SyncStore.Upload) throws -> Step {
            do {
                return try moved(blob, .copyLost)
            } catch is BlobFileFailure {
                return try moved(blob, .deferred)
            }
        }

        /// A refusal of one Blob's upload leaves that Blob to wait and the pass goes on to the next Blob, the push and
        /// the pull. A refusal that speaks for every request still ends the pass, and hub_storage_full ends the uploads.
        private func waits(_ blob: SyncStore.Upload, _ refused: Refusal) throws -> Step {
            if refused.code == .hubStorageFull {
                _ = try moved(blob, .deferred)
                return .hubFull
            }
            let forThePass = refused.code.map { SyncEngine.passRefusals.contains($0) } ?? false
            if refused.status == 401 || forThePass {
                throw SyncEngine.refusal(refused)
            }
            lastError = "the Hub refused a Blob upload: \(refused.status) \(refused.code?.rawValue ?? "")"
                .trimmingCharacters(in: .whitespaces)
            return try moved(blob, .deferred)
        }

        private func moved(_ blob: SyncStore.Upload, _ event: BlobEvent) throws -> Step {
            try store.onUpload(sha256: blob.sha256, event: event)
            return event == .deferred ? .deferred : .moved
        }

        /// A Hub that does not list an op of handwriting in applied_ops refuses the whole batch it is in, or the op for
        /// good, so it stays in the Outbox until the Hub is newer (HARNESS "앱이 지킬 것"). The Hub is asked only by a pass
        /// that has handwriting to send.
        private func withheldOps() throws -> Set<String> {
            if let withheld { return withheld }
            guard try store.hasInkToSend() else { return [] }
            let applied = Set(try orStop(try hub.hub()).appliedOps ?? [])
            let missing = Set([layerSave, layerAdopt, layerResolve]).subtracting(applied)
            withheld = missing
            return missing
        }

        private func push() throws {
            var most = SyncStore.maxBatch
            let withheld = try withheldOps()
            while true {
                let batch = try store.nextBatch(max: most, withholding: withheld)
                guard let first = batch.first else { return }
                switch try hub.mutations(epoch: try standing().epoch, bodies: batch.map(\.body)) {
                case .ok(let sent):
                    try store.onResults(sent.results)
                    if try store.firstPending(withholding: withheld) == first.mutationID { return }
                case .refused(let refused):
                    guard refused.status == 400, let code = refused.code, SyncEngine.batchRefusals.contains(code) else {
                        throw SyncEngine.refusal(refused)
                    }
                    if batch.count == 1 {
                        try store.refuse(mutationID: first.mutationID)
                        lastError = "a Mutation the Hub cannot read was set aside: \(code.rawValue)"
                        most = SyncStore.maxBatch
                    } else {
                        most = batch.count / 2
                    }
                }
            }
        }

        private func pull() throws {
            try store.beginPull()
            while true {
                if stopping() { throw HubTrouble.notReached("the pass was asked to stop before the pull ended") }
                let at = try standing()
                let received = try orStop(try hub.changes(epoch: at.epoch, since: at.cursor))
                if received.page.hubID != hub.hubID { throw Stop(outcome: .wrongHub) }
                try store.applyPage(received)
                if !received.page.hasMore { return }
                if received.page.nextSince <= at.cursor { throw Stop(outcome: .hubFailed) }
            }
        }

        private func heartbeat() throws {
            let backlog = try store.backlog()
            let status = DeviceStatus(
                appVersion: engine.appVersion,
                pendingUploadCount: backlog.pendingCaptures,
                pendingMutationCount: backlog.pendingMutations,
                rejectedMutationCount: backlog.rejectedMutations,
                lastSuccessfulSyncAt: engine.now(),
                lastError: lastError,
                cacheBytes: backlog.cacheBytes,
                outboxBytes: backlog.blobBytes
            )
            _ = try orStop(try hub.status(status))
        }

        private func orStop<T>(_ answer: Answer<T>) throws -> T {
            switch answer {
            case .ok(let value): return value
            case .refused(let refused): throw SyncEngine.refusal(refused)
            }
        }
    }

    /// What a refusal no operation handles itself means for the whole pass.
    private static func refusal(_ refused: Refusal) -> any Error {
        if refused.status == 409 && refused.code == .epochChanged {
            if case .string(let epoch)? = refused.error?.details?["epoch"], isUUID(epoch) {
                return EpochChanged(epoch: epoch)
            }
            return Stop(outcome: .hubFailed)
        }
        if refused.status == 401 {
            if refused.code == .deviceRevoked { return Stop(outcome: .revoked) }
            if refused.code == .deviceDormant { return Stop(outcome: .dormant) }
            return Stop(outcome: .unauthorized)
        }
        if refused.code == .contractTooOld { return Stop(outcome: .contractTooOld) }
        return Stop(outcome: .hubFailed)
    }

    /// A pass follows a 409 epoch_changed this many times before it leaves the rest to the next pass.
    private static let epochRounds = 3

    /// Finalizes that may answer incomplete before the upload starts over from a new session.
    private static let finalizeRounds = 3

    private static let uploadRounds = 2

    /// What SyncStore.stop keeps for each outcome only the user can mend. Unauthorized is not one: a pass made with a
    /// token since replaced gets it, and the next pass with the new token goes through (#19).
    static let stops: [SyncOutcome: String] = [
        .revoked: ErrorCode.deviceRevoked.rawValue,
        .wrongHub: "wrong_hub",
        .contractTooOld: "\(ErrorCode.contractTooOld.rawValue):\(contractVersion)",
    ]

    /// Refusals besides 401 that speak for every request of the pass, whichever operation drew them.
    private static let passRefusals: Set<ErrorCode> = [.contractTooOld, .epochChanged]

    /// The codes of a 400 that refuses a batch for one Mutation in it (openapi/sync.yaml postMutations).
    private static let batchRefusals: Set<ErrorCode> = [.invalidRequest, .notCanonical]

    private static func chunks(of size: Int64, by chunkSize: Int64) -> [Int64] {
        Array(0..<chunkCount(of: size, by: chunkSize))
    }

    /// Rounds up without adding chunkSize to size, which a Hub's chunk_size near Int64.max would overflow.
    private static func chunkCount(of size: Int64, by chunkSize: Int64) -> Int64 {
        size / chunkSize + (size % chunkSize == 0 ? 0 : 1)
    }

    /// The missing_chunks of an incomplete, or nil when they are not chunks of the session.
    private static func missingChunks(_ refused: Refusal, of session: UploadSession) -> [Int64]? {
        guard case .array(let listed)? = refused.error?.details?["missing_chunks"] else { return nil }
        let count = chunkCount(of: session.size, by: session.chunkSize)
        var missing: [Int64] = []
        for value in listed {
            guard case .integer(let index) = value, (0..<count).contains(index) else { return nil }
            missing.append(index)
        }
        return missing
    }
}
