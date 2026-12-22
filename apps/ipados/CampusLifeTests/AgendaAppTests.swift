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

    /// The background time asked for, in order.
    final class CheckTime: BackgroundTime, @unchecked Sendable {
        @MainActor private(set) var steps: [String] = []
        @MainActor private(set) var expired: (@MainActor @Sendable () -> Void)?

        @MainActor func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier {
            steps.append("begin")
            self.expired = expired
            return UIBackgroundTaskIdentifier(rawValue: 7)
        }

        @MainActor func end(_ id: UIBackgroundTaskIdentifier) { steps.append("end \(id.rawValue)") }
    }

    static let task = UITestHub.task

    let checkTime = CheckTime()
    let inbox: URL
    let directory: URL
    let parts: Parts
    let clock: SetClock
    let presenter: AlarmPresenter
    let services: AppServices

    /// The seeded Hub's Items pulled, on 2026-03-05 in Seoul, the day the task is due.
    init() throws {
        let launch = try UITestHub.launch("seeded", trouble: nil)
        directory = launch.directory
        inbox = launch.inbox
        parts = try StorageScreenTests.parts(launch)
        launch.started(parts)
        _ = try parts.link.sync(allowLarge: true)
        let clock = try SetClock("2026-03-05T00:00:00.000Z")
        self.clock = clock
        presenter = AlarmPresenter(routes: ItemRoutes())
        services = AppServices(
            parts: parts, opened: launch.inbox, wake: Wake(), routes: presenter.routes, now: { clock.now }, timer: AsleepTimer(),
            checkTime: checkTime, permission: { .refused }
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
        let first = WindowText(routes: services.routes)
        let second = WindowText(routes: services.routes)
        presenter.tapped("class:\(Self.task):1772496000000")
        #expect(first.take(inFront: true) == nil)

        presenter.tapped("reminder:\(Self.task):1772496000000")

        #expect(first.take(inFront: false) == nil)
        #expect(second.take(inFront: true) == Self.task)
        #expect(first.take(inFront: true) == nil)
    }

    /// The text typed in one window holds back that window alone.
    @Test func theItemWaitsForTheTextOfTheWindowItIsTypedInAndAnotherWindowTakesIt() {
        let writing = WindowText(routes: services.routes)
        let other = WindowText(routes: services.routes)
        let note = UUID()
        writing.set(note, typed: true)

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(writing.take(inFront: true) == nil)
        #expect(other.take(inFront: true) == Self.task)

        presenter.tapped("reminder:\(Self.task):1772496000000")
        #expect(writing.take(inFront: true) == nil)
        writing.set(note, typed: false)
        #expect(writing.take(inFront: true) == Self.task)
    }

    /// The file is taken in either way; the window with text says so and stays.
    @Test func aFileOpenedInAWindowWithTextIsTakenInAndTheWindowSaysSoAndStays() async throws {
        let window = WindowText(routes: services.routes)
        let editor = UUID()
        let file = inbox.appending(path: "합성.txt", directoryHint: .notDirectory)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        window.set(editor, typed: true)

        try Data("synthetic".utf8).write(to: file)
        #expect(!window.open(file, with: services))
        #expect(try await eventually { window.received == .kept })
        #expect(!FileManager.default.fileExists(atPath: file.path))
        window.set(editor, typed: false)
        #expect(window.received == nil)

        try Data("synthetic 2".utf8).write(to: file)
        #expect(window.open(file, with: services))
        #expect(try await eventually { !FileManager.default.fileExists(atPath: file.path) })
        #expect(window.received == nil)
    }

    /// The system made the window again: the Item it had open opens, and an Item opened by then stays.
    @Test func aWindowMadeAgainOpensTheItemItHadOpenUnlessOneIsOpenByThen() {
        let window = services.agenda.window()
        window.restore(nil)
        #expect(window.state.openItem == nil)
        window.restore(Self.task)
        #expect(window.state.openItem == Self.task)
        window.restore(UITestHub.note)
        #expect(window.state.openItem == Self.task)
    }

    /// A check made while a pass holds the store asks for time in the background until it is stored.
    @Test func aCheckThatWaitsForAPassHoldsBackgroundTimeUntilItIsStored() async throws {
        services.agenda.reload()
        #expect(try await eventually { bucket() == .today })
        let row = try #require(services.agenda.state.list?.rows.first { $0.itemID == Self.task })
        let window = services.agenda.window()
        let link = parts.link
        let taken = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            try? link.betweenPasses {
                taken.signal()
                release.wait()
            }
        }
        #expect(await Task.detached { Self.wait(for: taken) }.value)
        #expect(checkTime.steps.isEmpty)

        window.check(row)
        #expect(window.state.line(over: services.agenda.state) == .storing(title: "트리 복습"))
        #expect(try await eventually { checkTime.steps == ["begin"] })
        checkTime.expired?()
        #expect(checkTime.steps == ["begin", "end 7"])
        services.agenda.lookAgain()
        #expect(try await eventually { checkTime.steps == ["begin", "end 7", "begin"] })

        release.signal()
        #expect(try await eventually { checkTime.steps == ["begin", "end 7", "begin", "end 7"] })
        #expect(try await eventually { window.state.line(over: services.agenda.state) == .stored(title: "트리 복습") })
    }

    nonisolated static func wait(for semaphore: DispatchSemaphore) -> Bool {
        semaphore.wait(timeout: .now() + 10) == .success
    }

    @Test func theLineNamesTheItemAndVoiceOverHearsItOnceTheCheckIsStoredOrFailed() {
        #expect(AgendaRows.text(.storing(title: "보고서")) == "'보고서' 저장하는 중")
        #expect(AgendaRows.announcement(.storing(title: "보고서")) == nil)
        #expect(AgendaRows.text(.stored(title: "보고서")) == "'보고서' 끝냄으로 표시했습니다.")
        #expect(AgendaRows.announcement(.stored(title: "보고서"))?.contains("되돌리기") == true)
        #expect(AgendaRows.text(.failed(title: "보고서")) == "'보고서' 저장하지 못했습니다. 다시 누르세요.")
        #expect(AgendaRows.announcement(.failed(title: "보고서")) == AgendaRows.text(.failed(title: "보고서")))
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
