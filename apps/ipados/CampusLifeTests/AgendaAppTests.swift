import CampusLifeKit
import Foundation
import Testing
import UIKit
import Wire

@testable import CampusLife

/// "할 일" in the app (#176 PR1): its windows over one list, the day read from the clock again, and the way from a tapped
/// notification to one window. The rules are the kit's, tested there.
@MainActor
@Suite(.serialized)
final class AgendaAppTests {
    /// A clock set by hand.
    final class SetClock: @unchecked Sendable {
        private let lock = NSLock()
        private var at: Instant

        init(_ text: String) throws { at = try Instant(parsing: text) }

        var now: Instant {
            lock.lock()
            defer { lock.unlock() }
            return at
        }

        func set(_ text: String) throws {
            let next = try Instant(parsing: text)
            lock.lock()
            at = next
            lock.unlock()
        }
    }

    /// A timer that has not come to its time, as on an iPad asleep.
    struct AsleepTimer: PassTimer {
        func soon(_ work: @escaping @Sendable () -> Void) {}
        func after(milliseconds: Int64, _ work: @escaping @Sendable () -> Void) {}
    }

    static let task = UITestHub.task

    let directory: URL
    let parts: Parts
    let clock: SetClock
    let presenter: AlarmPresenter
    let services: AppServices

    /// The seeded Hub's Items pulled, on 2026-03-05 in Seoul, the day the task is due.
    init() throws {
        let launch = try UITestHub.launch("seeded", trouble: nil)
        directory = launch.directory
        parts = try StorageScreenTests.parts(launch)
        launch.started(parts)
        _ = try parts.link.sync(allowLarge: true)
        let clock = try SetClock("2026-03-05T00:00:00.000Z")
        self.clock = clock
        presenter = AlarmPresenter(routes: ItemRoutes())
        services = AppServices(
            parts: parts, opened: launch.inbox, wake: Wake(), routes: presenter.routes, now: { clock.now }, timer: AsleepTimer(),
            permission: { .refused }
        )
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    func bucket() -> AgendaList.Bucket? {
        services.agenda.state.list?.buckets.first { $0.value.contains { $0.itemID == Self.task } }?.key
    }

    func eventually(_ check: () -> Bool) async throws -> Bool {
        for _ in 0..<200 {
            if check() { return true }
            try await Task.sleep(for: .milliseconds(50))
        }
        return check()
    }

    @Test func twoWindowsShareTheListAndEachKeepsItsOwnItemAndCheck() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        let first = services.agenda.window()
        let second = services.agenda.window()

        first.open(Self.task)
        first.check(row)

        #expect(first.state.openItem == Self.task)
        #expect(first.state.lastCheck?.row == row)
        #expect(try await eventually { services.agenda.state.list?.rows.first { $0.itemID == Self.task }?.checked == true })
        #expect(second.state.openItem == nil)
        #expect(second.state.lastCheck == nil)

        first.undoCheck()
        #expect(try await eventually {
            services.agenda.state.list?.rows.first { $0.itemID == Self.task }?.progress == .inProgress
        })
        #expect(first.state.openItem == Self.task)
    }

    @Test(arguments: [
        Notification.Name.NSSystemClockDidChange, .NSSystemTimeZoneDidChange, UIApplication.significantTimeChangeNotification,
    ])
    func theDayIsReadAgainWhenTheClockIsSetAndWhenTheAppComesToTheFront(_ told: Notification.Name) async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })

        try clock.set("2026-03-05T15:00:00.000Z")
        NotificationCenter.default.post(name: told, object: nil)
        #expect(try await eventually { bucket() == .past })

        try clock.set("2026-03-03T01:00:00.000Z")
        await services.becameActive()
        #expect(try await eventually { bucket() == .thisWeek })
    }

    /// A tap that launched the app waits until a window is in front; the second window finds nothing left to open.
    @Test func aTappedRemindersItemIsTakenByOneWindowInFrontAndAClasssLeadsNowhere() {
        presenter.tapped("class:\(Self.task):1772496000000")
        #expect(services.routes.take(inFront: true) == nil)

        presenter.tapped("reminder:\(Self.task):1772496000000")

        #expect(services.routes.take(inFront: false) == nil)
        #expect(services.routes.take(inFront: true) == Self.task)
        #expect(services.routes.take(inFront: true) == nil)
    }

    @Test func theRowSaysWhatItIsWhenAndThatItIsCancelled() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() != nil })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })

        #expect(AgendaRows.line(row) == "마감 · 2026-03-05 10:00")

        try pull(Change(entity: .item, id: Self.task, rev: 1_000, deleted: false, data: [
            "id": .string(Self.task), "kind": .string("task"), "schema_version": .integer(1), "title": .string("트리 복습"),
            "due_at": .string("2026-03-05T01:00:00.000Z"), "fields": .object(["progress": .string("cancelled")]), "rev": .integer(1_000),
        ]))
        services.agenda.reload()
        #expect(try await eventually { services.agenda.state.list?.rows.contains { $0.itemID == Self.task && $0.cancelled } == true })
        let cancelled = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        #expect(AgendaRows.line(cancelled) == "마감 · 2026-03-05 10:00 · 취소됨")
    }

    /// Pulls change into the store the services opened, on a connection of its own.
    private func pull(_ change: Change) throws {
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: directory.appending(path: "hub-copies", directoryHint: .isDirectory), now: { 0 }),
            now: { Instant.current() }
        )
        try sync.beginPull()
        let page = ChangesPage(hubID: UITestHub.hubID, epoch: UITestHub.epoch, changes: [change], nextSince: change.rev, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }
}
