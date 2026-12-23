import CampusLifeKit
import Foundation
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// #16 PR6 6b in the app: the document types that hand this app a copy, the "수집" screen's ways in (a file imported,
/// a file opened in this app, text pasted), its list and its discard, and the parts that make Captures.
@MainActor
@Suite(.serialized)
final class CaptureScreenTests {
    let root: URL
    let inbox: URL
    let parts: Parts
    let launch: Launch
    let time = ChunkTasksTests.HeldTime()
    let told = AgendaAppTests.Told()
    /// Where the parts of refused(_:) keep their store.
    var refusing: URL?

    init() throws {
        root = FileManager.default.temporaryDirectory.appending(path: "capture-\(UUID().uuidString)", directoryHint: .isDirectory)
        inbox = root.appending(path: "Inbox", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        launch = try UITestHub.launch("seeded", trouble: nil)
        parts = try Parts(
            at: launch.directory, deviceName: "시험 iPad", keychainService: launch.keychainService, transports: launch.transports,
            notifications: CountingCenter(), settings: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!)
        )
        launch.started(parts)
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    func screen() -> CaptureScreen {
        CaptureScreen(parts: parts, inbox: inbox, time: time, announcer: announcer(), run: { $0() })
    }

    func announcer() -> Announcer { Announcer(post: { [told] in told.tell($0) }) }

    func file(_ name: String, _ content: String) throws -> URL {
        let url = root.appending(path: name, directoryHint: .notDirectory)
        try Data(content.utf8).write(to: url)
        return url
    }

    func eventually(seconds: Int = 30, _ check: () throws -> Bool) async rethrows -> Bool {
        for _ in 0..<(seconds * 20) {
            if try check() { return true }
            try? await Task.sleep(for: .milliseconds(50))
        }
        return try check()
    }

    // MARK: the document types (P10, fact 8)

    @Test func anyFileAnotherAppOffersCanBeOpenedHereAsACopy() throws {
        let info = try #require(Bundle.main.infoDictionary)
        let types = try #require(info["CFBundleDocumentTypes"] as? [[String: Any]])
        try #require(types.count == 1)
        #expect(types[0]["LSItemContentTypes"] as? [String] == ["public.data"])
        #expect(types[0]["LSHandlerRank"] as? String == "Alternate")
        #expect(types[0]["CFBundleTypeName"] as? String != nil)
        #expect(info["LSSupportsOpeningDocumentsInPlace"] as? Bool == false)
        #expect(info["CFBundleDisplayName"] as? String == "CampusLife")
    }

    // MARK: the ways in

    @Test func filesImportedAreOneCaptureOfImportWithTheirNamesAndTypes() throws {
        let screen = screen()
        let pdf = try file("강의자료.pdf", "%PDF-1.4 synthetic")
        let text = try file("메모.txt", "합성 메모")

        screen.importFiles([pdf, text], into: nil)

        #expect(screen.notice == .kept)
        try #require(screen.rows.count == 1)
        #expect(screen.rows[0].origin == Origin(type: .import))
        #expect(screen.rows[0].files == 2)
        #expect(screen.rows[0].name == "강의자료.pdf")
        let attachments = try sent(screen.rows[0].id)
        let named = Set(attachments.map { "\(Self.text($0["original_filename"])) \(Self.text($0["declared_mime"]))" })
        #expect(named == ["강의자료.pdf application/pdf", "메모.txt text/plain"])
        #expect(time.counts.begun == 1)
        #expect(time.counts.ended == 1)
    }

    @Test func aFolderAmongTheFilesIsRefusedAndNothingIsCaptured() throws {
        let screen = screen()
        let folder = root.appending(path: "폴더", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)

        screen.importFiles([try file("a.pdf", "a"), folder], into: nil)

        #expect(screen.notice == .folder)
        #expect(screen.rows.isEmpty)
        #expect(try parts.captures.recent().isEmpty)
        #expect(time.counts.begun == 1)
        #expect(time.counts.ended == 1)
    }

    @Test func aFileImportedIntoALectureOfACourseWithNoPolicyIsLocalOnlyAndAboutTheDaysSession() throws {
        let screen = screen()
        _ = try parts.link.sync(allowLarge: true)
        screen.reload()
        #expect(screen.courses.map(\.id) == [UITestHub.course])
        let day = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 9)!, tz: "Asia/Seoul")

        screen.importFiles([try file("3주차.pdf", "%PDF-1.4 week 3")], into: Shares.Lecture(courseID: UITestHub.course, day: day))

        let attachments = try sent(try #require(screen.rows.first).id)
        try #require(attachments.count == 1)
        #expect(attachments[0]["cloud_policy"] == .string("local_only"))
        // The import started a pass; the store is read between passes, as the screens read it.
        let items = try parts.link.betweenPasses { try parts.items.items() }
        let session = try #require(items.first { $0.kind == .lectureSession && $0.title == "자료구조 2026-03-09" })
        guard case .string(let attachment)? = attachments[0]["id"] else {
            Issue.record("no attachment id")
            return
        }
        let relation = "attachment:\(attachment)|about|item:\(session.id)"
        #expect(try parts.link.cached(["relation"]).contains { $0.id == relation })
    }

    @Test func aFileOpenedInThisAppIsAShareCaptureAndLeavesTheInbox() throws {
        let screen = screen()
        try Data("opened".utf8).write(to: inbox.appending(path: "공지.pdf"))
        try Data("another".utf8).write(to: inbox.appending(path: "시간표.png"))

        screen.takeInbox()
        screen.takeInbox()

        #expect(screen.rows.count == 2)
        #expect(Set(screen.rows.map(\.origin)) == [Origin(type: .share)])
        #expect(Set(screen.rows.compactMap(\.name)) == ["공지.pdf", "시간표.png"])
        #expect(try FileManager.default.contentsOfDirectory(atPath: inbox.path).isEmpty)
    }

    /// One entry of the Inbox that fails does not hold back the rest: a folder, which can never be taken, leaves the
    /// folder; any other failure stays for a later launch; the notice says so.
    @Test func anEntryThatFailsDoesNotHoldBackTheFilesAfterIt() throws {
        let screen = screen()
        try FileManager.default.createDirectory(at: inbox.appending(path: "a 폴더", directoryHint: .isDirectory), withIntermediateDirectories: true)
        try Data("later".utf8).write(to: inbox.appending(path: "b 공지.pdf"))
        let locked = inbox.appending(path: "c 잠김.pdf")
        try Data("locked".utf8).write(to: locked)
        try FileManager.default.setAttributes([.posixPermissions: 0o000], ofItemAtPath: locked.path)

        screen.takeInbox()

        #expect(screen.rows.compactMap(\.name) == ["b 공지.pdf"])
        #expect(try FileManager.default.contentsOfDirectory(atPath: inbox.path) == ["c 잠김.pdf"])
        guard case .failed = screen.notice else {
            Issue.record("the failure is not noticed: \(String(describing: screen.notice))")
            return
        }
    }

    /// A file that fails stays to be tried again, so its failure is what the notice says, even with a folder after it.
    @Test func aFailureBeforeAFolderIsStillNoticed() throws {
        let screen = screen()
        let locked = inbox.appending(path: "a 잠김.pdf")
        try Data("locked".utf8).write(to: locked)
        try FileManager.default.setAttributes([.posixPermissions: 0o000], ofItemAtPath: locked.path)
        try FileManager.default.createDirectory(at: inbox.appending(path: "b 폴더", directoryHint: .isDirectory), withIntermediateDirectories: true)

        screen.takeInbox()

        #expect(try FileManager.default.contentsOfDirectory(atPath: inbox.path) == ["a 잠김.pdf"])
        guard case .failed = screen.notice else {
            Issue.record("the failure that stays is not noticed: \(String(describing: screen.notice))")
            return
        }
    }

    /// Only folders failing: the notice says a folder cannot be taken.
    @Test func onlyAFolderFailingIsNoticedAsAFolder() throws {
        let screen = screen()
        try FileManager.default.createDirectory(at: inbox.appending(path: "a 폴더", directoryHint: .isDirectory), withIntermediateDirectories: true)

        screen.takeInbox()

        #expect(try FileManager.default.contentsOfDirectory(atPath: inbox.path).isEmpty)
        #expect(screen.notice == .folder)
    }

    /// A cold "Open in" runs the launch's take and onOpenURL's at once: the file is still one Capture.
    @Test func twoTakesAtOnceMakeOneCaptureOfAFile() throws {
        try Data("opened".utf8).write(to: inbox.appending(path: "공지.pdf"))
        let screen = CaptureScreen(
            parts: parts, inbox: inbox, time: time, announcer: announcer(), run: { DispatchQueue.global().async(execute: $0) }
        )
        let entered = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        let link = parts.link
        DispatchQueue.global().async {
            try? link.betweenPasses {
                entered.signal()
                release.wait()
            }
        }
        entered.wait()

        screen.takeInbox()
        screen.takeInbox()
        // Both list and copy, then wait at the gate the pass holds.
        Thread.sleep(forTimeInterval: 0.4)
        release.signal()
        let end = Date().addingTimeInterval(30)
        while (try? FileManager.default.contentsOfDirectory(atPath: inbox.path).isEmpty) != true && Date() < end {
            Thread.sleep(forTimeInterval: 0.05)
        }
        Thread.sleep(forTimeInterval: 0.4)

        #expect(try parts.captures.recent().count == 1)
    }

    /// "Open in" while the app runs: what onOpenURL hands the services takes the Inbox.
    @Test func aFileOpenedInThisAppWhileItRunsIsTaken() async throws {
        let services = AppServices(parts: parts, opened: inbox, wake: Wake(time: ChunkTasksTests.HeldTime()))
        let file = inbox.appending(path: "열린 공지.pdf")
        try Data("opened".utf8).write(to: file)

        services.opened(file)

        #expect(await eventually { (try? parts.captures.recent().map(\.name)) == ["열린 공지.pdf"] })
        #expect(await eventually { (try? FileManager.default.contentsOfDirectory(atPath: inbox.path).isEmpty) == true })
    }

    /// A file another app opened in this one while it was not running is taken as the app starts.
    @Test func aFileLeftInTheInboxIsTakenAsTheAppStarts() async throws {
        var launch = try UITestHub.launch("seeded", trouble: nil)
        launch.inbox = inbox
        try Data("left".utf8).write(to: inbox.appending(path: "남은 공지.pdf"))
        let parts = try Parts(
            at: launch.directory, deviceName: "시험 iPad", keychainService: launch.keychainService, transports: launch.transports,
            notifications: CountingCenter(), settings: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!)
        )

        let services = AppServices.started(parts, launch, wake: Wake(time: ChunkTasksTests.HeldTime()))

        #expect(await eventually { (try? parts.captures.recent().map(\.name)) == ["남은 공지.pdf"] })
        #expect(await eventually { (try? FileManager.default.contentsOfDirectory(atPath: inbox.path).isEmpty) == true })
        _ = services
    }

    /// The system puts a copy of a file opened in this app in Documents/Inbox, and the app's launch looks there.
    @Test func theInboxIsTheFolderTheSystemPutsOpenedFilesIn() throws {
        let inbox = Parts.inboxDirectory()
        #expect(inbox.lastPathComponent == "Inbox")
        #expect(inbox.deletingLastPathComponent().standardizedFileURL == URL.documentsDirectory.standardizedFileURL)
        #expect(try Launch.current().inbox == inbox)
    }

    // MARK: the import sheet's day (D11)

    @Test func aDayPickedJustAfterMidnightInSeoulIsThatDay() {
        let instant = Date(timeIntervalSince1970: 1_772_983_800) // 2026-03-08T15:30Z, 03-09 00:30 in Seoul
        #expect(CaptureScreen.localDay(instant) == LocalDay(date: CalendarDate(year: 2026, month: 3, day: 9)!, tz: "Asia/Seoul"))
    }

    @Test func theSheetsLectureIsTheChosenCourseOnTheChosenDay() {
        let instant = Date(timeIntervalSince1970: 1_772_983_800)
        let day = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 9)!, tz: "Asia/Seoul")
        #expect(CaptureScreen.lecture(course: UITestHub.course, on: instant) == Shares.Lecture(courseID: UITestHub.course, day: day))
        #expect(CaptureScreen.lecture(course: "", on: instant) == nil)
    }

    @Test func pastedTextIsAManualCaptureAURLAloneItsURL() throws {
        let screen = screen()

        screen.paste(["https://example.invalid/notice"])
        screen.paste(["내일 휴강"])
        screen.paste([" \n"])

        #expect(screen.notice == .nothing)
        #expect(screen.rows.map(\.origin) == [Origin(type: .manual), Origin(type: .manual)])
        #expect(screen.rows.map(\.name) == [nil, "https://example.invalid/notice"])
        #expect(screen.rows.map(\.files) == [1, 0])
    }

    /// P13 through the screen: 51 Captures show the latest 50, newest first.
    @Test func theListShowsTheLatestFiftyNewestFirst() throws {
        let screen = screen()
        var made: [String] = []
        for n in 1...51 {
            made.append(try #require(try parts.shares.keep(origin: Origin(type: .manual), text: "https://example.invalid/\(n)", files: [])))
        }

        screen.reload()

        #expect(screen.rows.count == 50)
        #expect(screen.rows.map(\.id) == Array(made.suffix(50).reversed()))
    }

    // MARK: the parts

    /// P9: a Capture is written while no pass holds the store, the app's link being the gate.
    @Test func aCaptureWaitsForThePassThatHoldsTheStore() throws {
        let entered = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        let link = parts.link
        DispatchQueue.global().async {
            try? link.betweenPasses {
                entered.signal()
                release.wait()
            }
        }
        entered.wait()
        let done = Flag()
        let shares = parts.shares
        DispatchQueue.global().async {
            _ = try? shares.keep(origin: Origin(type: .manual), text: "https://example.invalid/held", files: [])
            done.set()
        }

        Thread.sleep(forTimeInterval: 0.4)
        #expect(!done.isSet)
        release.signal()
        let end = Date().addingTimeInterval(30)
        while !done.isSet && Date() < end {
            Thread.sleep(forTimeInterval: 0.05)
        }
        #expect(done.isSet)
    }

    @Test func copiesLeftHalfWayGoAsTheAppStarts() throws {
        let blobs = launch.directory.appending(path: "blobs", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: blobs, withIntermediateDirectories: true)
        try Data("half".utf8).write(to: blobs.appending(path: "incoming-\(UUID().uuidString).part"))

        _ = try Parts(
            at: launch.directory, deviceName: "시험 iPad", keychainService: launch.keychainService, transports: launch.transports,
            notifications: CountingCenter(), settings: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!)
        )

        #expect(try FileManager.default.contentsOfDirectory(atPath: blobs.path).filter { $0.hasSuffix(".part") }.isEmpty)
    }

    /// Fact 9: UITestHub takes the upload and the commit, and feeds the Capture back, so a Capture the app makes there
    /// shows "보냄".
    @Test func aCaptureMadeThroughTheAppsPartsIsSentToUITestHub() async throws {
        let services = AppServices(parts: parts, wake: Wake(time: ChunkTasksTests.HeldTime()))
        let id = try #require(try parts.shares.keep(
            origin: Origin(type: .import), text: nil, files: [.bytes(UITestHub.pages(1), filename: "합성.pdf", mime: "application/pdf")]
        ))

        #expect(try await eventually { try parts.captures.recent().first { $0.id == id }?.transfer == .committed })
        #expect(await eventually { (try? parts.link.cached(["capture"]).contains { $0.id == id }) == true })
        _ = services
    }

    // MARK: "버리기" (P12, #253)

    /// A refused capture.commit, discarded from its row, leaves the list; the same question answered in another window says
    /// nothing more.
    @Test func aRefusedCaptureIsDiscardedFromItsRow() throws {
        let (screen, parts) = try refused(["https://example.invalid/refused"])
        let row = try #require(screen.rows.first)
        #expect(row.transfer == .needsAttention)
        #expect(CaptureView.question(row) == """
            https://example.invalid/refused · \(RejectedView.when(answeredAtMs: row.createdAt.millisecondsSinceEpoch))
            Hub가 받지 않은 기록입니다. 적어 둔 링크나 메모가 지워집니다.
            """)
        let asked = try #require(row.refused)

        screen.discard(asked)
        #expect(screen.rows.isEmpty)
        #expect(try parts.captures.recent().isEmpty)

        screen.discard(asked)
        #expect(screen.notice == .kept)
        #expect(told.texts.isEmpty)
    }

    /// The file asked about stayed with another Capture, which has gone since: the original is not deleted unsaid. The row
    /// says that it stays until the user answers what is asked now.
    @Test func oneThatChangedWhileItWasAskedStaysAndItsRowSaysSo() throws {
        let (screen, parts) = try refused(["같은 메모", "같은 메모"])
        let ids = screen.rows.map(\.id)
        let before = try screen.rows.map { try #require($0.refused) }
        #expect(before.allSatisfy { $0.originals.isEmpty })
        // The list has not been read since.
        #expect(try parts.captures.discardRejected(before[1]) == .dropped)

        screen.discard(before[0])

        #expect(screen.notice == .notDropped(id: ids[0], why: nil))
        #expect(CaptureView.left(ids[0], screen.notice) == "그 사이 이 기록이 달라져 버리지 않았습니다.")
        #expect(CaptureView.left(ids[1], screen.notice) == nil)
        #expect(CaptureView.text(.notDropped(id: ids[0], why: nil)) == nil)
        #expect(told.texts == ["그 사이 이 기록이 달라져 버리지 않았습니다."])
        let now = try #require(screen.rows.first?.refused)
        #expect(now.originals.count == 1)

        screen.discard(now)

        #expect(screen.notice == nil)
        #expect(try parts.captures.recent().isEmpty)
    }

    /// Read again as it was, the row still says so; not once it is another, nor once another Capture was dropped.
    @Test(arguments: [false, true]) func whatWasNotDroppedIsSaidUntilItsRowChangesOrAnotherIsDropped(isAnother: Bool) throws {
        let (screen, parts) = try refused(["https://example.invalid/refused", "같은 메모", "같은 메모"])
        let before = try screen.rows.map { try #require($0.refused) }
        screen.discard(before[1])
        screen.discard(before[0])
        screen.reload()
        #expect(screen.notice == .notDropped(id: before[0].captureID, why: nil))

        if isAnother {
            screen.discard(before[2])
        } else {
            // The bytes are another Capture's too again.
            _ = try parts.shares.keep(origin: Origin(type: .manual), text: "같은 메모", files: [])
            screen.reload()
        }

        #expect(screen.notice == nil)
    }

    @Test func aDropThatTheStoreCannotDoIsSaidInItsRowEachTime() throws {
        let (screen, parts) = try refused(["https://example.invalid/refused"])
        let asked = try #require(screen.rows.first?.refused)
        let store = try SQLiteConnection(path: #require(refusing).appending(path: "store.db").path)
        try store.execute(script: "CREATE TRIGGER stuck BEFORE DELETE ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'stuck'); END;")

        screen.discard(asked)
        screen.discard(asked)

        let said = try #require(CaptureView.left(asked.captureID, screen.notice))
        #expect(said.hasPrefix("버리지 못했습니다. ") && said.contains("stuck"), "\(said)")
        #expect(told.texts == [said, said])
        #expect(try parts.captures.recent().first?.refused == asked)
    }

    @Test func whatWasNotDroppedIsSaidUntilTheUserLeavesTheScreen() async throws {
        let (screen, _) = try refused(["같은 메모", "같은 메모"])
        let before = try screen.rows.map { try #require($0.refused) }
        let app = try AgendaAppTests()
        let (window, host) = try app.show(AnyView(CaptureView(screen: screen)))
        defer { window.isHidden = true }
        host.view.layoutIfNeeded()
        screen.discard(before[1])
        screen.discard(before[0])
        #expect(screen.notice == .notDropped(id: before[0].captureID, why: nil))

        host.rootView = AnyView(EmptyView())

        #expect(try await app.eventually { screen.notice == nil })
    }

    /// Both screens of the app tell VoiceOver, by the one that the app speaks with.
    @Test func theAppTellsVoiceOverOfWhatWasNotDropped() async throws {
        let (_, parts) = try refused(["같은 메모", "같은 메모"])
        let services = AppServices(parts: parts, wake: Wake(time: ChunkTasksTests.HeldTime()), announcer: announcer())
        services.capture.reload()
        services.rejected.reload()
        #expect(await eventually { services.capture.rows.count == 2 && services.rejected.entries.count == 2 })
        let asked = try services.capture.rows.map { try #require($0.refused) }
        let commit = try #require(services.rejected.entries.first { $0.entityID == asked[0].captureID })

        services.capture.discard(asked[1])
        try #require(await eventually { services.capture.rows.count == 1 })
        services.capture.discard(asked[0])
        #expect(await eventually { told.texts == ["그 사이 이 기록이 달라져 버리지 않았습니다."] }, "\(told.texts)")

        // A capture.commit is not dropped there.
        services.rejected.discard(commit)
        #expect(await eventually { told.texts.last == "그 사이 이 변경이 달라져 버리지 않았습니다." }, "\(told.texts)")
    }

    /// The Captures of texts, each pasted alone, that the Hub refused.
    private func refused(_ texts: [String]) throws -> (CaptureScreen, Parts) {
        let refusing = try UITestHub.launch("seeded", trouble: "refuses-captures")
        self.refusing = refusing.directory
        let parts = try Parts(
            at: refusing.directory, deviceName: "시험 iPad", keychainService: refusing.keychainService, transports: refusing.transports,
            notifications: CountingCenter(), settings: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!)
        )
        refusing.started(parts)
        let screen = CaptureScreen(parts: parts, inbox: inbox, time: time, announcer: announcer(), run: { $0() })
        for text in texts { screen.paste([text]) }
        _ = try parts.link.sync(allowLarge: true)
        screen.reload()
        return (screen, parts)
    }

    final class Flag: @unchecked Sendable {
        private let lock = NSLock()
        private var value = false

        var isSet: Bool {
            lock.lock()
            defer { lock.unlock() }
            return value
        }

        func set() {
            lock.lock()
            value = true
            lock.unlock()
        }
    }

    private static func text(_ value: JSONValue?) -> String {
        if case .string(let text)? = value { return text }
        return "-"
    }

    /// The Attachments of the Capture id as UITestHub fed them back after a pass.
    private func sent(_ id: String) throws -> [[String: JSONValue]] {
        _ = try parts.link.sync(allowLarge: true)
        return try parts.link.cached(["attachment"]).compactMap { row -> [String: JSONValue]? in
            guard case .object(let data) = try WireJSON.decode(JSONValue.self, from: Data(row.data.utf8)),
                  data["capture_id"] == .string(id) else { return nil }
            return data
        }
    }
}
