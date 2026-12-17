import Foundation
import Testing

@testable import CampusLifeKit

/// A clock turned by hand: work runs, in the order it is due, only as the test moves time on.
final class ManualTimer: PassTimer, @unchecked Sendable {
    private let lock = NSLock()
    private var now: Int64 = 0
    private var order = 0
    private var waiting: [(at: Int64, order: Int, work: @Sendable () -> Void)] = []

    func soon(_ work: @escaping @Sendable () -> Void) {
        add(0, work)
    }

    func after(milliseconds: Int64, _ work: @escaping @Sendable () -> Void) {
        add(milliseconds, work)
    }

    /// Runs what is due within the milliseconds, the work it adds included, and leaves the clock at their end.
    func advance(by milliseconds: Int64) {
        lock.lock()
        let end = now + milliseconds
        lock.unlock()
        while let work = next(until: end) {
            work()
        }
        lock.lock()
        now = end
        lock.unlock()
    }

    private func add(_ milliseconds: Int64, _ work: @escaping @Sendable () -> Void) {
        lock.lock()
        defer { lock.unlock() }
        order += 1
        waiting.append((now + milliseconds, order, work))
    }

    private func next(until end: Int64) -> (@Sendable () -> Void)? {
        lock.lock()
        defer { lock.unlock() }
        guard let index = waiting.indices.filter({ waiting[$0].at <= end })
            .min(by: { (waiting[$0].at, waiting[$0].order) < (waiting[$1].at, waiting[$1].order) })
        else { return nil }
        let due = waiting.remove(at: index)
        now = due.at
        return due.work
    }
}

/// The sync passes while the app is open, as Android's SyncScheduler keeps them with WorkManager: one as the app opens
/// with a link, one each period, none in the background, and none by themselves once a pass needs the user.
final class ForegroundScheduleTests {
    final class Passes: @unchecked Sendable {
        private let lock = NSLock()
        private var ran = 0
        private var results: [Result<SyncOutcome, any Error>] = []
        var outcome: Result<SyncOutcome, any Error> = .success(.synced())

        var count: Int {
            lock.lock()
            defer { lock.unlock() }
            return ran
        }

        var ended: [Result<SyncOutcome, any Error>] {
            lock.lock()
            defer { lock.unlock() }
            return results
        }

        func pass() throws -> SyncOutcome {
            lock.lock()
            ran += 1
            let outcome = self.outcome
            lock.unlock()
            return try outcome.get()
        }

        func end(_ result: Result<SyncOutcome, any Error>) {
            lock.lock()
            results.append(result)
            lock.unlock()
        }
    }

    struct Broken: Error {}

    static let period = ForegroundSchedule.periodMilliseconds

    let timer = ManualTimer()
    let passes = Passes()
    let schedule: ForegroundSchedule

    init() {
        schedule = ForegroundSchedule(timer: timer)
        schedule.use(pass: { [passes] in try passes.pass() }, ended: { [passes] in passes.end($0) })
    }

    @Test func thePeriodIsAndroids15Minutes() {
        #expect(Self.period == 15 * 60 * 1000)
    }

    @Test func openingTheAppWithALinkRunsAPassAtOnce() {
        schedule.keepPeriodic()
        timer.advance(by: 0)

        #expect(passes.count == 1)
    }

    @Test func aPassRunsAgainEachPeriodWhileTheAppIsOpen() {
        schedule.keepPeriodic()
        timer.advance(by: 0)
        timer.advance(by: Self.period - 1)
        #expect(passes.count == 1)

        timer.advance(by: 1)
        #expect(passes.count == 2)
        timer.advance(by: Self.period)
        #expect(passes.count == 3)
    }

    @Test func keepingThePassesAgainStartsNoSecondRound() {
        schedule.keepPeriodic()
        schedule.keepPeriodic()
        timer.advance(by: 0)
        #expect(passes.count == 1)

        timer.advance(by: Self.period)

        #expect(passes.count == 2)
    }

    @Test func noPassRunsByItselfInTheBackgroundAndOneRunsAsTheAppComesBack() {
        schedule.keepPeriodic()
        timer.advance(by: 0)

        schedule.wentToBackground()
        timer.advance(by: 3 * Self.period)
        #expect(passes.count == 1)

        schedule.becameActive()
        schedule.wentToBackground()
        schedule.becameActive()
        timer.advance(by: 0)
        #expect(passes.count == 2)
        timer.advance(by: Self.period)
        #expect(passes.count == 3)
    }

    /// #16 PR6 P6: started in the background to take ended chunk tasks, the app plans no pass by itself until it comes
    /// to the front.
    @Test func aScheduleStartedInTheBackgroundRunsNoPassByItselfUntilTheAppComesToTheFront() {
        let woken = ForegroundSchedule(timer: timer, active: false)
        woken.use(pass: { [passes] in try passes.pass() }, ended: { [passes] in passes.end($0) })
        woken.keepPeriodic()
        timer.advance(by: 2 * Self.period)
        #expect(passes.count == 0)

        woken.becameActive()
        timer.advance(by: 0)

        #expect(passes.count == 1)
    }

    @Test func passesKeptInTheBackgroundStartAsTheAppComesBack() {
        schedule.wentToBackground()
        schedule.keepPeriodic()
        timer.advance(by: Self.period)
        #expect(passes.count == 0)

        schedule.becameActive()
        timer.advance(by: 0)

        #expect(passes.count == 1)
    }

    @Test func afterAStopNoPassRunsByItselfUntilTheUserActs() {
        schedule.keepPeriodic()
        timer.advance(by: 0)

        schedule.stopUntilUserActs()
        timer.advance(by: 3 * Self.period)
        #expect(passes.count == 1)
        schedule.wentToBackground()
        schedule.becameActive()
        timer.advance(by: 3 * Self.period)
        #expect(passes.count == 1)

        schedule.requestSync()
        timer.advance(by: 3 * Self.period)
        #expect(passes.count == 2)
        schedule.keepPeriodic()
        timer.advance(by: 0)
        #expect(passes.count == 3)
        timer.advance(by: Self.period)
        #expect(passes.count == 4)
    }

    @Test(arguments: [SyncOutcome.unauthorized, .revoked, .wrongHub, .contractTooOld])
    func aPassThatNeedsTheUserStopsThePassesThatRunByThemselves(_ outcome: SyncOutcome) {
        passes.outcome = .success(outcome)
        schedule.keepPeriodic()
        timer.advance(by: 0)

        timer.advance(by: 3 * Self.period)

        #expect(passes.count == 1)
    }

    @Test(arguments: [SyncOutcome.synced(largeWaiting: true, deferred: true), .notPaired, .hubNotReached, .hubFailed, .dormant])
    func aPassThatMayWorkLaterKeepsThePassesGoing(_ outcome: SyncOutcome) {
        passes.outcome = .success(outcome)
        schedule.keepPeriodic()
        timer.advance(by: 0)

        timer.advance(by: Self.period)

        #expect(passes.count == 2)
    }

    @Test func aPassAskedForWhileOneWaitsIsThatPass() {
        schedule.requestSync()
        schedule.requestSync()
        timer.advance(by: 0)
        #expect(passes.count == 1)

        schedule.requestSync()
        timer.advance(by: 0)

        #expect(passes.count == 2)
    }

    @Test func eachPassEndsWithWhatItGaveOrTheFailureItThrew() throws {
        schedule.requestSync()
        timer.advance(by: 0)
        passes.outcome = .failure(Broken())
        schedule.requestSync()
        timer.advance(by: 0)

        let ended = passes.ended
        try #require(ended.count == 2)
        #expect(try ended[0].get() == .synced())
        #expect(throws: Broken.self) { try ended[1].get() }
        timer.advance(by: 3 * Self.period)
        #expect(passes.count == 2)
    }

    /// #16 PR6 P5: in the background the woken pass is the only pass; one asked for there, as a chunk task ends,
    /// waits and runs once as the app comes to the front.
    @Test func aPassAskedForInTheBackgroundWaitsAndRunsOnceAsTheAppComesToTheFront() {
        schedule.keepPeriodic()
        timer.advance(by: 0)
        #expect(passes.count == 1)
        schedule.wentToBackground()

        schedule.requestSync()
        schedule.requestSync()
        timer.advance(by: 2 * Self.period)
        #expect(passes.count == 1)

        schedule.becameActive()
        timer.advance(by: 0)
        #expect(passes.count == 2)
        timer.advance(by: Self.period - 1)
        #expect(passes.count == 2)
    }

    @Test func aPassAskedForByAnAppStartedInTheBackgroundRunsOnlyOnceItComesToTheFront() {
        let woken = ForegroundSchedule(timer: timer, active: false)
        woken.use(pass: { [passes] in try passes.pass() }, ended: { [passes] in passes.end($0) })

        woken.requestSync()
        timer.advance(by: 2 * Self.period)
        #expect(passes.count == 0)

        woken.becameActive()
        timer.advance(by: 0)
        #expect(passes.count == 1)
        timer.advance(by: 2 * Self.period)
        #expect(passes.count == 1)
    }

    /// A pass asked for in the front that has not started when the app leaves waits for the front too: the woken pass
    /// is the only one in the background.
    @Test func aPassAskedForInTheFrontThatHasNotStartedWhenTheAppLeavesWaitsForTheFront() {
        schedule.requestSync()
        schedule.wentToBackground()
        timer.advance(by: 0)
        #expect(passes.count == 0)

        schedule.becameActive()
        timer.advance(by: 0)
        #expect(passes.count == 1)
    }

    @Test func aPassAskedForInTheBackgroundRunsOnceAndNotAgainAtTheNextReturn() {
        let woken = ForegroundSchedule(timer: timer, active: false)
        woken.use(pass: { [passes] in try passes.pass() }, ended: { [passes] in passes.end($0) })
        woken.requestSync()
        woken.becameActive()
        timer.advance(by: 0)
        #expect(passes.count == 1)

        woken.wentToBackground()
        woken.becameActive()
        timer.advance(by: 2 * Self.period)
        #expect(passes.count == 1)
    }
}
