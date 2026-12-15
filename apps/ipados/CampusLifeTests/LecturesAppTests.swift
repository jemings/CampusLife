import AVFoundation
import CampusLifeKit
import Foundation
import Testing
import UIKit
import Wire

@testable import CampusLife

/// What only the app shows of #16 PR8d, and the entry point every evidence card goes through (PR8a review #11):
/// AppServices.open on the cache, the "강의" section, the screen model, and a recording copy without an extension
/// played by its media type (decision 10).
@MainActor
@Suite(.serialized)
final class LecturesAppTests {
    let directory: URL
    let parts: Parts
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
    static let pdf = String(repeating: "ab", count: 32)
    static let segment = String(repeating: "cd", count: 32)
    static let photo = String(repeating: "ef", count: 32)
    static let capture = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let unplaced = "26fd2706-8baf-433b-82eb-8c7fada847db"

    init() throws {
        directory = FileManager.default.temporaryDirectory.appending(path: "lectures-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let defaults = try #require(UserDefaults(suiteName: "lectures-\(UUID().uuidString)"))
        parts = try Parts(
            at: directory, deviceName: "시험 iPad", keychainService: "campuslife.lectures.\(UUID().uuidString)",
            notifications: CountingCenter(), settings: DefaultsStore(defaults: defaults)
        )
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    func pull(_ changes: [Change]) throws {
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: directory.appending(path: "hub-copies", directoryHint: .isDirectory), now: { 0 }),
            now: { Instant.current() }
        )
        try sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        try sync.beginPull()
        let page = ChangesPage(hubID: Self.hub, epoch: Self.epoch, changes: changes, nextSince: changes.last?.rev ?? 0, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }

    static func change(_ entity: EntityName, _ id: String, _ rev: Int64, _ data: [String: JSONValue]) -> Change {
        Change(entity: entity, id: id, rev: rev, deleted: false, data: data)
    }

    /// A PDF file, a recording of one segment with its timeline, and a recording without one.
    func pullMaterial() throws {
        let start: Int64 = 1_000_000_000_000
        func event(_ type: String, _ ms: Int64) -> JSONValue {
            .object(["type": .string(type), "mono_ns": .integer(start + ms * 1_000_000), "media_pos_ms": .integer(ms)])
        }
        func capture(_ id: String, timeline: JSONValue?) -> [String: JSONValue] {
            var data: [String: JSONValue] = [
                "id": .string(id), "device_id": .string("5b4a3c2d-1e0f-4a9b-8c7d-6e5f4a3b2c1d"),
                "created_at": .string("2026-03-16T00:30:00.000Z"), "origin": .object(["type": .string("record")]),
            ]
            data["timeline"] = timeline
            return data
        }
        func attachment(_ id: String, capture: String, blob: String, role: String, mime: String, seq: Int64? = nil, name: String? = nil) -> [String: JSONValue] {
            var data: [String: JSONValue] = [
                "id": .string(id), "capture_id": .string(capture), "blob_sha256": .string(blob), "role": .string(role),
                "detected_mime": .string(mime), "cloud_policy": .string("local_only"),
            ]
            data["seq"] = seq.map(JSONValue.integer)
            data["original_filename"] = name.map(JSONValue.string)
            return data
        }
        let timeline: JSONValue = .object([
            "boot_id": .string("b"), "anchors": .array([]), "events": .array([event("start", 0), event("stop", 3000)]),
        ])
        try pull([
            Self.change(.capture, Self.capture, 1, capture(Self.capture, timeline: timeline)),
            Self.change(.capture, Self.unplaced, 2, capture(Self.unplaced, timeline: nil)),
            Self.change(.attachment, "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a21", 3, attachment(
                "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a21", capture: Self.capture, blob: Self.pdf, role: "file", mime: "application/pdf", name: "트리.pdf"
            )),
            Self.change(.attachment, "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a22", 4, attachment(
                "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a22", capture: Self.capture, blob: Self.segment, role: "audio_segment", mime: "audio/mp4", seq: 0
            )),
            Self.change(.attachment, "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a23", 5, attachment(
                "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a23", capture: Self.unplaced, blob: String(repeating: "12", count: 32),
                role: "audio_segment", mime: "audio/mp4", seq: 0
            )),
            Self.change(.attachment, "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a24", 6, attachment(
                "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a24", capture: Self.capture, blob: Self.photo, role: "photo", mime: "image/jpeg"
            )),
        ])
    }

    /// Waits until check holds, for at most ten seconds.
    func eventually(_ check: () -> Bool) async -> Bool {
        for _ in 0..<200 {
            if check() { return true }
            try? await Task.sleep(for: .milliseconds(50))
        }
        return check()
    }

    // MARK: AppServices.open (PR8a review #11)

    @Test func aPdfPageOpensTheCitedFileByItsNameAtThatPage() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)

        services.open(.pdfPage(blob: Self.pdf, page: 2, box: nil))

        #expect(await eventually { services.materials.session?.page == 1 })
        #expect(services.materials.session?.subject == .cited(blob: Self.pdf, name: "트리.pdf"))
        #expect(services.materials.place == nil)
    }

    @Test func aPlaceInARecordingPlaysItsSegmentAsItsMediaType() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)

        services.open(.mediaTime(anchor: .capture(Self.capture), startMs: 1000, endMs: 2500))

        #expect(await eventually { services.materials.place == .time(ms: 1000, mediaType: "audio/mp4") })
        #expect(services.materials.session?.subject == .cited(blob: Self.segment, name: nil))
    }

    @Test func aPlaceTheRecordingCannotFindSaysSoAndOpensNothing() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)

        services.open(.mediaTime(anchor: .capture(Self.unplaced), startMs: 1000, endMs: 2500))

        #expect(await eventually { services.materials.missed == "녹음에서 이 자리를 찾지 못함" })
        #expect(services.materials.session == nil)
    }

    @Test func aPhotoOpensAsAPicture() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)

        services.open(.imageRegion(blob: Self.photo, box: [.number(0.1), .number(0.1), .number(0.5), .number(0.5)]))

        #expect(await eventually { services.materials.place == .picture })
        #expect(services.materials.session?.subject == .cited(blob: Self.photo, name: nil))
    }

    // MARK: "강의"

    @Test func theSidebarHasALecturesRow() {
        #expect(SidebarSection.allCases.contains(.lectures))
        #expect(SidebarSection.lectures.title == "강의")
    }

    @Test func aReloadListsTheSessionsOfTheCacheOnTheScreen() async throws {
        let course = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
        let session = "2c4e6a8b-0d1f-4a3c-8e5a-7b9d1f3a5c7e"
        try pull([
            Self.change(.item, course, 1, [
                "id": .string(course), "kind": .string("course"), "schema_version": .integer(1), "title": .string("자료구조"),
                "fields": .object([:]), "rev": .integer(1),
            ]),
            Self.change(.item, session, 2, [
                "id": .string(session), "kind": .string("lecture_session"), "schema_version": .integer(1), "title": .string("3주차"),
                "fields": .object(["course_id": .string(course), "date": .object(["date": .string("2026-03-16"), "tz": .string("Asia/Seoul")])]),
                "rev": .integer(2),
            ]),
        ])
        let services = AppServices(parts: parts)

        services.reload()

        #expect(await eventually { services.lectures.courses.first?.sessions.map(\.id) == [session] })
        services.lectures.open(session: session)
        #expect(await eventually { services.lectures.note == .missing(.none) })
        #expect(services.lectures.detail?.course == "자료구조")
    }

    // MARK: playing a copy without an extension (decision 10)

    /// A short AAC recording made as the test runs, saved as the copies are: named by its sha256, no extension.
    func copyWithoutExtension() throws -> URL {
        let data = UITestHub.recordingData(seconds: 1)
        try #require(!data.isEmpty)
        let file = directory.appending(path: String(repeating: "9", count: 64), directoryHint: .notDirectory)
        try data.write(to: file)
        return file
    }

    @Test func aRecordingCopyWithoutAnExtensionIsReadyToPlayByItsMediaType() async throws {
        let player = MediaPane.player(file: try copyWithoutExtension(), mediaType: "audio/mp4")

        #expect(await eventually { player.currentItem?.status == .readyToPlay })
        #expect(player.currentItem?.status != .failed, "\(String(describing: player.currentItem?.error))")
    }

    @Test func aSeekMarksItsTimeAtOnce() throws {
        let playback = Playback()
        playback.load(file: try copyWithoutExtension(), mediaType: "audio/mp4", at: 400)
        #expect(playback.shownMs == 400)

        playback.seek(750)

        #expect(playback.shownMs == 750)
    }
}
