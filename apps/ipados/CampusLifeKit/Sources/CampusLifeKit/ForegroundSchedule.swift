import Foundation

/// Where a ForegroundSchedule runs its work: the app's is a queue of its own, a test's turns its clock by hand.
public protocol PassTimer: Sendable {
    /// Runs work soon, one piece at a time with the rest.
    func soon(_ work: @escaping @Sendable () -> Void)
    /// Runs work, one piece at a time with the rest, once the milliseconds have gone by.
    func after(milliseconds: Int64, _ work: @escaping @Sendable () -> Void)
}

/// The sync passes of an app that is open. Passes that run in the background come with the background uploader
/// (#16 PR6).
public final class ForegroundSchedule: SyncSchedule, @unchecked Sendable {
    public static let periodMilliseconds: Int64 = 15 * 60_000

    public init(timer: any PassTimer) {}

    public func use(pass: @escaping @Sendable () throws -> SyncOutcome, ended: @escaping @Sendable (Result<SyncOutcome, any Error>) -> Void) {}

    public func requestSync() {}

    public func keepPeriodic() {}

    public func requestLarge() {}

    public func stopUntilUserActs() {}

    public func becameActive() {}

    public func wentToBackground() {}
}
