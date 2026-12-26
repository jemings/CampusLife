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
    /// Called after each change, on the thread of the pass that made it.
    public var changed: (@Sendable () -> Void)?

    private let lock = NSLock()
    private var current = FeedRead.unknown
    private var changes = 0

    public init() {}

    public var read: FeedRead { standing().read }

    /// again is set before the cache is emptied, and whole after the last page is in it.
    func set(_ read: FeedRead) {
        lock.lock()
        let isNew = current != read
        if isNew {
            current = read
            changes += 1
        }
        lock.unlock()
        if isNew { changed?() }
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
