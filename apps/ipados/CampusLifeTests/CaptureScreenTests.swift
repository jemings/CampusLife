import CampusLifeKit
import Foundation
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
        CaptureScreen(parts: parts, inbox: inbox, time: time, run: { $0() })
    }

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

    @Test func aFileImportedIntoACoursesLectureTakesTheCoursesPolicyAndIsAboutTheDaysSession() throws {
        let screen = screen()
        _ = try parts.link.sync(allowLarge: true)
        screen.reload()
        #expect(screen.courses.map(\.id) == [UITestHub.course])
        let day = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 9)!, tz: "Asia/Seoul")

        screen.importFiles([try file("3주차.pdf", "%PDF-1.4 week 3")], into: Shares.Lecture(courseID: UITestHub.course, day: day))

        let attachments = try sent(try #require(screen.rows.first).id)
        try #require(attachments.count == 1)
        #expect(attachments[0]["cloud_policy"] == .string("local_only"))
        let session = try #require(try parts.items.items().first { $0.kind == .lectureSession && $0.title == "자료구조 2026-03-09" })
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

    /// A refused capture.commit, discarded from its row, leaves the list.
    @Test func aRefusedCaptureIsDiscardedFromItsRow() async throws {
        let refusing = try UITestHub.launch("seeded", trouble: "refuses-captures")
        let parts = try Parts(
            at: refusing.directory, deviceName: "시험 iPad", keychainService: refusing.keychainService, transports: refusing.transports,
            notifications: CountingCenter(), settings: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!)
        )
        refusing.started(parts)
        let screen = CaptureScreen(parts: parts, inbox: inbox, time: time, run: { $0() })
        screen.paste(["https://example.invalid/refused"])
        let id = try #require(screen.rows.first).id
        #expect(try await eventually {
            screen.reload()
            return screen.rows.first?.transfer == .needsAttention
        })

        screen.discard(id)

        #expect(screen.rows.isEmpty)
        #expect(try parts.captures.recent().isEmpty)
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
