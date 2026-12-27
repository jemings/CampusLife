import Foundation

/// How much of the Hub's feed the cache holds, as this process has seen it (Android's data/FeedRead.kt): a row missing
/// from the cache is one the Hub does not have only once the feed was read to its end.
public enum FeedRead: Sendable, Hashable {
    /// No pull has ended in this process yet.
    case unknown
    /// The cache is filled from the feed's start, as after an epoch change (D24): what is missing may still come.
    case again
    /// A pull has ended, and the cache was not emptied since.
    case whole
}

/// The one place that says how much of the feed the cache holds: the SyncStore that fills the cache sets it, and what reads
/// the cache asks for it with its rows.
public final class Feed: @unchecked Sendable {
    private let lock = NSLock()
    private var current = FeedRead.unknown
    private var changes = 0
    private var follower: (@Sendable () -> Void)?
    private var moveFollowers: [@Sendable () -> Void] = []

    public init() {}

    public var read: FeedRead { standing().read }

    /// Has changed called after each change of read, on the thread of the pass that made it.
    func follow(_ changed: @escaping @Sendable () -> Void) { lock.withLock { follower = changed } }

    /// Has moved called too each time this process moved to another Hub, on the thread that did: what a screen has open of the
    /// one before, or offers of it, is not the new one's, and was not deleted.
    public func followMoves(_ moved: @escaping @Sendable () -> Void) { lock.withLock { moveFollowers.append(moved) } }

    /// The cache of the Hub before is empty.
    func moved() { lock.withLock { moveFollowers }.forEach { $0() } }

    /// again is set before the cache is emptied, and whole after the last page is in it.
    func set(_ read: FeedRead) {
        lock.lock()
        let isNew = current != read
        if isNew {
            current = read
            changes += 1
        }
        let follower = follower
        lock.unlock()
        if isNew { follower?() }
    }

    /// What rows reads of the cache, with how much of the feed that held: again when it changed as they were read.
    func over<T>(_ rows: () throws -> T) rethrows -> (T, FeedRead) {
        let before = standing()
        let held = try rows()
        return (held, standing().changes == before.changes ? before.read : .again)
    }

    private func standing() -> (read: FeedRead, changes: Int) {
        lock.lock()
        defer { lock.unlock() }
        return (current, changes)
    }
}
