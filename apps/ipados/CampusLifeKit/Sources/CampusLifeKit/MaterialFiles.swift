import Foundation

/// The file a screen opens for a Blob (#76 decision 5, as Android's MaterialFiles): the original kept here, else the
/// copy fetched before, else one fetched from the Hub hub names now. A fetched copy is handed out only once its bytes
/// hashed to the sha256 and are on the disk under that name, so a viewer never reads bytes the Hub did not send for it.
/// Over a metered network, a Blob with more than largeBytes still to come is fetched only when the open says so (#76
/// decision 4, D7, #16 decision 14). An open runs on the caller's thread and waits for what it fetches.
public final class MaterialFiles: @unchecked Sendable {
    /// Where opening a Blob stands; open ends with ready, unavailable or large, and gives progress on the way.
    public enum Opened: Sendable, Hashable {
        /// The Blob is this file. It may still go before it is read: an original to LocalCleanup, a fetched copy to the
        /// most bytes, another fetch's room, a prune or a clear. A reader that finds it gone opens again.
        case ready(URL)
        /// bytes of the Blob's of are here.
        case progress(bytes: Int64, of: Int64)
        case unavailable(Reason)
        /// Over a metered network, bytes of the Blob were still to come, past the large size. The size comes with the
        /// Hub's answer, so the request went and the answer was closed after its head: none of its body was kept.
        case large(bytes: Int64)
    }

    /// Why a Blob did not open, under Android's names.
    public enum Reason: String, Sendable, Hashable, CaseIterable {
        /// No Hub is paired to fetch from.
        case notPaired = "NOT_PAIRED"
        /// No answer of the Hub, or one this client cannot act on now.
        case offline = "OFFLINE"
        /// The Hub does not hold the Blob, as after a purge.
        case notOnHub = "NOT_ON_HUB"
        /// The Hub refused the token; the sync's reissue mends that, not this.
        case unauthorized = "UNAUTHORIZED"
        /// The answer came from a Hub other than the one paired, as after it was restored elsewhere.
        case otherHub = "OTHER_HUB"
        /// The bytes never hashed to the sha256, or this device failed to write or name them with room left.
        case damaged = "DAMAGED"
        /// The volume lacks room for the rest of the Blob and HubCopies.roomMargin, or filled up while it was written.
        case noRoom = "NO_ROOM"
        /// The copies were cleared, or the Blob's part pruned, while it came; opening again fetches it anew.
        case cleared = "CLEARED"
    }

    /// D7's large size, the one the uploads keep to.
    public static let largeBytes = SyncEngine.largeBlobBytes

    /// The fetch that resumes the part, and one more from the start when the part turned out not to start the Blob.
    static let attempts = 2
    static let bufferBytes = 64 * 1024

    public let copies: HubCopies
    private let originals: BlobFiles
    private let hub: @Sendable () -> HubClient?
    private let metered: @Sendable () -> Bool
    private let largeBytes: Int64
    /// Writes bytes at the end of the part; only tests put a failing write here.
    private let append: @Sendable (FileHandle, Data) throws -> Void

    /// A held lock, and how many opens hold or wait for it.
    private final class BlobLock {
        let lock = NSLock()
        var holders = 0
    }

    /// A lock per Blob, there while an open holds or waits for it: two opens of one Blob never write one part.
    private let locksLock = NSLock()
    private var locks: [String: BlobLock] = [:]

    /// metered has no default, so an app that forgets it does not build.
    public convenience init(
        originals: BlobFiles, copies: HubCopies, hub: @escaping @Sendable () -> HubClient?,
        metered: @escaping @Sendable () -> Bool, largeBytes: Int64 = MaterialFiles.largeBytes
    ) {
        self.init(originals: originals, copies: copies, hub: hub, metered: metered, largeBytes: largeBytes) { handle, bytes in
            try handle.write(contentsOf: bytes)
        }
    }

    init(
        originals: BlobFiles, copies: HubCopies, hub: @escaping @Sendable () -> HubClient?,
        metered: @escaping @Sendable () -> Bool, largeBytes: Int64, append: @escaping @Sendable (FileHandle, Data) throws -> Void
    ) {
        self.originals = originals
        self.copies = copies
        self.hub = hub
        self.metered = metered
        self.largeBytes = largeBytes
        self.append = append
    }

    /// Opens sha256; a name that is not a sha256 is damaged. A fetch cut short leaves its part for the next open to
    /// finish; one stopped by stopped does the same and throws CancellationError, the only error open throws. large is
    /// the user's yes to a large Blob over a metered network.
    public func open(
        _ sha256: String, large: Bool = false, stopped: () -> Bool = { false }, progress: (Opened) -> Void = { _ in }
    ) throws -> Opened {
        guard isSHA256(sha256) else { return .unavailable(.damaged) }
        if let ready = here(sha256) { return ready }
        return try locked(sha256) { try opened(sha256, large: large, stopped: stopped, progress: progress) }
    }

    /// The user's "내려받은 자료 지우기": the originals kept here stay; the kept copies go too.
    public func clear() {
        copies.clear()
    }

    private func locked<T>(_ sha256: String, _ body: () throws -> T) rethrows -> T {
        locksLock.lock()
        let blobLock = locks[sha256] ?? BlobLock()
        locks[sha256] = blobLock
        blobLock.holders += 1
        locksLock.unlock()
        blobLock.lock.lock()
        defer {
            blobLock.lock.unlock()
            locksLock.lock()
            blobLock.holders -= 1
            if blobLock.holders == 0 { locks[sha256] = nil }
            locksLock.unlock()
        }
        return try body()
    }

    private func here(_ sha256: String) -> Opened? {
        if originals.has(sha256) { return .ready(originals.file(sha256)) }
        return copies.copy(sha256).map(Opened.ready)
    }

    /// Fetches with the Hub hub names now, unless an open of the same Blob did meanwhile. A fetch a clear or a prune
    /// took is not fetched again: what is here opens, else why nothing does.
    private func opened(_ sha256: String, large: Bool, stopped: () -> Bool, progress: (Opened) -> Void) throws -> Opened {
        if let ready = here(sha256) { return ready }
        guard let client = hub() else { return .unavailable(.notPaired) }
        if let end = try fetched(client, sha256, large: large, stopped: stopped, progress: progress) { return end }
        if let ready = here(sha256) { return ready }
        return .unavailable(hub() == nil ? .notPaired : .cleared)
    }

    /// Nil when a clear or prune took the fetch on the way.
    private func fetched(
        _ client: HubClient, _ sha256: String, large: Bool, stopped: () -> Bool, progress: (Opened) -> Void
    ) throws -> Opened? {
        do {
            return try copies.fetching(sha256) { fetch in
                try self.fetch(client, fetch, large: large, stopped: stopped, progress: progress)
            }
        } catch is HubCopies.Taken {
            return nil
        } catch let cancelled as CancellationError {
            throw cancelled
        } catch let trouble as HubTrouble {
            switch trouble {
            case .notReached, .unreadable: return .unavailable(.offline)
            case .otherHub: return .unavailable(.otherHub)
            }
        } catch {
            return .unavailable(failed())
        }
    }

    /// Why writing, syncing or naming failed, as far as the user can act on it.
    private func failed() -> Reason {
        copies.shortOfRoom() ? .noRoom : .damaged
    }

    private enum Step {
        case whole
        case elsewhere
        case noRoom
        case notWritten
        case large(Int64)
    }

    /// Resumes the part from where it ends (D22). A part found not to start the Blob, by a 206 that starts elsewhere or
    /// by its hash once whole, is dropped, and the Blob comes again from the start, once.
    private func fetch(
        _ client: HubClient, _ fetch: HubCopies.Fetch, large: Bool, stopped: () -> Bool, progress: (Opened) -> Void
    ) throws -> Opened {
        for _ in 0..<Self.attempts {
            try fetch.check()
            let from = fetch.partLength()
            let step: Step
            switch try client.blob(sha256: fetch.sha256, from: from, take: { bytes in
                try write(fetch, from: from, bytes, large: large, stopped: stopped, progress: progress)
            }) {
            case .ok(let written):
                step = written
            case .refused(let refusal):
                switch refusal.status {
                case 416: step = .whole
                case 404: return .unavailable(.notOnHub)
                case 401: return .unavailable(.unauthorized)
                default: return .unavailable(.offline)
                }
            }
            switch step {
            case .large(let bytes): return .large(bytes: bytes)
            case .noRoom: return .unavailable(.noRoom)
            case .notWritten: return .unavailable(failed())
            case .elsewhere: fetch.dropPart()
            case .whole:
                if let copy = try fetch.promote() { return .ready(copy) }
            }
        }
        return .unavailable(.damaged)
    }

    /// Bytes from the start of the Blob are its start whatever was asked; others must continue the part. A fetch a
    /// clear or prune took while the request was on its way ends here, before any question. A large rest over a metered
    /// network is left unread unless large.
    private func write(
        _ fetch: HubCopies.Fetch, from: Int64, _ bytes: BlobBytes, large: Bool, stopped: () -> Bool,
        progress: (Opened) -> Void
    ) throws -> Step {
        try fetch.check()
        if bytes.start != from && bytes.start != 0 { return .elsewhere }
        let toCome = bytes.size - bytes.start
        if !large && toCome > largeBytes && metered() { return .large(toCome) }
        if try !fetch.makeRoom(from: bytes.start, size: bytes.size) { return .noRoom }
        progress(.progress(bytes: bytes.start, of: bytes.size))
        do {
            try fetch.writePart(from: bytes.start) { handle in
                try pump(bytes, into: handle, fetch: fetch, stopped: stopped, progress: progress)
            }
            return .whole
        } catch is Unwritable {
            return .notWritten
        }
    }

    /// A write to the part that failed: the disk's trouble, not the connection's.
    private struct Unwritable: Error {
        let error: any Error
    }

    /// Writes the rest of the Blob, and stops at the next buffer once the fetch is taken or the open stopped. A read of
    /// the answer that fails, or ends before the Blob does, is the connection lost; the part keeps what came.
    private func pump(
        _ bytes: BlobBytes, into handle: FileHandle, fetch: HubCopies.Fetch, stopped: () -> Bool, progress: (Opened) -> Void
    ) throws {
        var at = bytes.start
        while at < bytes.size {
            if stopped() { throw CancellationError() }
            try fetch.check()
            let read = try bytes.body.read(max: Int(min(Int64(Self.bufferBytes), bytes.size - at)))
            if read.isEmpty { throw HubTrouble.notReached("the answer ended \(bytes.size - at) bytes short") }
            do {
                try append(handle, read)
            } catch {
                throw Unwritable(error: error)
            }
            at += Int64(read.count)
            progress(.progress(bytes: at, of: bytes.size))
        }
    }
}
