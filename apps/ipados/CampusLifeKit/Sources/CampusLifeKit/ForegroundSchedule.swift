import Foundation

/// Where a ForegroundSchedule runs its work: the app's is a queue of its own, a test's turns its clock by hand.
public protocol PassTimer: Sendable {
    /// Runs work soon, one piece at a time with the rest.
    func soon(_ work: @escaping @Sendable () -> Void)
    /// Runs work, one piece at a time with the rest, once the milliseconds have gone by.
    func after(milliseconds: Int64, _ work: @escaping @Sendable () -> Void)
}

/// The sync passes of an app that is open, as Android's SyncScheduler keeps them with WorkManager: a pass when asked,
/// and while the passes are kept, one at once and one each period the app stays active. In the background only the
/// system's chunk tasks run, and the one pass the app runs when they wake it (#16 PR6 P5): no pass is planned there.
public final class ForegroundSchedule: SyncSchedule, @unchecked Sendable {
    /// Android's SyncScheduler.PERIOD_MINUTES.
    public static let periodMilliseconds: Int64 = 15 * 60_000

    private let timer: any PassTimer
    private let lock = NSLock()
    private var pass: (@Sendable () throws -> SyncOutcome)?
    private var ended: (@Sendable (Result<SyncOutcome, any Error>) -> Void)?
    private var asked = false
    /// A pass was asked for while the app was not in the front; it runs as the app comes there.
    private var waiting = false
    private var kept = false
    private var active = true
    /// Moves on each time the periodic passes stop or start again, so a tick from an earlier round does nothing.
    private var round = 0

    /// active: false when the system started the app in the background, as it does to hand over ended chunk tasks
    /// (#16 PR6 P6): the passes that run by themselves wait until the app comes to the front.
    public init(timer: any PassTimer, active: Bool = true) {
        self.timer = timer
        self.active = active
    }

    /// What a pass runs, and what is told of how each one ended.
    public func use(pass: @escaping @Sendable () throws -> SyncOutcome, ended: @escaping @Sendable (Result<SyncOutcome, any Error>) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        self.pass = pass
        self.ended = ended
    }

    /// A pass that waits already sends this change too, so asking again adds nothing. Out of the front, as when a chunk
    /// task ends in the background, the pass waits for the front: there the woken pass is the only one (#16 PR6 P5).
    public func requestSync() {
        lock.lock()
        defer { lock.unlock() }
        guard active else {
            waiting = true
            return
        }
        ask()
    }

    public func keepPeriodic() {
        lock.lock()
        defer { lock.unlock() }
        if kept { return }
        kept = true
        if active {
            startRound()
        }
    }

    /// Nothing to plan: the app's passes allow large Blobs, and the system holds their chunk tasks for a network that is
    /// not expensive (#16 PR6 P8).
    public func requestLarge() {}

    public func stopUntilUserActs() {
        lock.lock()
        defer { lock.unlock() }
        kept = false
        round += 1
    }

    /// The app came to the foreground: kept passes start again with one at once.
    public func becameActive() {
        lock.lock()
        defer { lock.unlock() }
        if active { return }
        active = true
        let wanted = waiting
        waiting = false
        if kept {
            startRound()
        } else if wanted {
            ask()
        }
    }

    public func wentToBackground() {
        lock.lock()
        defer { lock.unlock() }
        active = false
        round += 1
    }

    /// Called with the lock held.
    private func startRound() {
        round += 1
        let round = self.round
        ask()
        tick(round)
    }

    /// Called with the lock held.
    private func ask() {
        if asked { return }
        asked = true
        timer.soon { [self] in run() }
    }

    private func tick(_ round: Int) {
        timer.after(milliseconds: Self.periodMilliseconds) { [self] in
            lock.lock()
            guard round == self.round else {
                lock.unlock()
                return
            }
            lock.unlock()
            requestSync()
            tick(round)
        }
    }

    /// A pass queued in the front that starts once the app has left it waits for the front, like one asked for there;
    /// a pass already running when the app leaves goes on (#172 Fix 2).
    private func run() {
        lock.lock()
        asked = false
        guard active else {
            waiting = true
            lock.unlock()
            return
        }
        let pass = self.pass
        let ended = self.ended
        lock.unlock()
        guard let pass else { return }
        let result = Result { try pass() }
        switch result {
        case .success(.unauthorized), .success(.revoked), .success(.wrongHub), .success(.contractTooOld):
            stopUntilUserActs()
        default:
            break
        }
        ended?(result)
    }
}
