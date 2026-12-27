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

    /// Pulls changes into the store these Parts opened, on a connection of its own, while the app leaves the store alone.
    func pull(_ changes: [Change]) throws {
        try parts.link.betweenPasses { try pulled(changes) }
    }

    private func pulled(_ changes: [Change]) throws {
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        let sync = SyncStore(
            db: db, files: BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: directory.appending(path: "hub-copies", directoryHint: .isDirectory), now: { 0 }),
            deviceID: { nil },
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
        let viewer = services.materials.window(works: services.ink)

        services.open(.pdfPage(blob: Self.pdf, page: 2, box: nil), in: viewer)

        #expect(await eventually { viewer.state.open?.page == 1 })
        #expect(viewer.state.open?.subject == .cited(blob: Self.pdf, name: "트리.pdf"))
        #expect(viewer.state.open?.place == nil)
    }

    @Test func aPlaceInARecordingPlaysItsSegmentAsItsMediaType() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)
        let viewer = services.materials.window(works: services.ink)

        services.open(.mediaTime(anchor: .capture(Self.capture), startMs: 1000, endMs: 2500), in: viewer)

        #expect(await eventually { viewer.state.open?.place == .time(ms: 1000, mediaType: "audio/mp4") })
        #expect(viewer.state.open?.subject == .cited(blob: Self.segment, name: nil))
    }

    @Test func aPlaceTheRecordingCannotFindSaysSoAndOpensNothing() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)
        let viewer = services.materials.window(works: services.ink)

        services.open(.mediaTime(anchor: .capture(Self.unplaced), startMs: 1000, endMs: 2500), in: viewer)

        #expect(await eventually { viewer.state.missed == "녹음에서 이 자리를 찾지 못함" })
        #expect(viewer.state.open == nil)
    }

    @Test func aPhotoOpensAsAPicture() async throws {
        try pullMaterial()
        let services = AppServices(parts: parts)
        let viewer = services.materials.window(works: services.ink)

        services.open(.imageRegion(blob: Self.photo, box: [.number(0.1), .number(0.1), .number(0.5), .number(0.5)]), in: viewer)

        #expect(await eventually { viewer.state.open?.place == .picture })
        #expect(viewer.state.open?.subject == .cited(blob: Self.photo, name: nil))
    }

    // MARK: "강의"

    @Test func theSidebarHasALecturesRow() {
        #expect(SidebarSection.allCases.contains(.lectures))
        #expect(SidebarSection.lectures.title == "강의")
    }

    static let course = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
    static let session = "2c4e6a8b-0d1f-4a3c-8e5a-7b9d1f3a5c7e"
    static let otherSession = "3c4e6a8b-0d1f-4a3c-8e5a-7b9d1f3a5c7f"

    /// The course and two of its sessions, without notes.
    func pullSessions() throws {
        func session(_ id: String, _ title: String, rev: Int64) -> Change {
            Self.change(.item, id, rev, [
                "id": .string(id), "kind": .string("lecture_session"), "schema_version": .integer(1), "title": .string(title),
                "fields": .object(["course_id": .string(Self.course), "date": .object(["date": .string("2026-03-16"), "tz": .string("Asia/Seoul")])]),
                "rev": .integer(rev),
            ])
        }
        try pull([
            Self.change(.item, Self.course, 1, [
                "id": .string(Self.course), "kind": .string("course"), "schema_version": .integer(1), "title": .string("자료구조"),
                "fields": .object([:]), "rev": .integer(1),
            ]),
            session(Self.session, "3주차", rev: 2),
            session(Self.otherSession, "4주차", rev: 3),
        ])
    }

    @Test func aReloadListsTheSessionsOfTheCacheOnTheScreen() async throws {
        try pullSessions()
        let services = AppServices(parts: parts)

        services.reload()

        #expect(await eventually { services.lectures.courses.first?.sessions.count == 2 })
        let detail = services.lectures.detailScreen()
        detail.open(session: Self.session)
        #expect(await eventually { detail.note == .missing(.none) })
        #expect(detail.detail?.course == "자료구조")
    }

    /// The iPad shows the app in several windows, all on one AppServices: each 강의 상세 reads its own session, and
    /// leaving one leaves the others as they were (orchestrator decision 2026-12-16).
    @Test func twoDetailsOnTwoSessionsEachKeepTheirOwnAndClosingOneLeavesTheOther() async throws {
        try pullSessions()
        let services = AppServices(parts: parts)
        let one = services.lectures.detailScreen()
        let two = services.lectures.detailScreen()

        one.open(session: Self.session)
        two.open(session: Self.otherSession)

        #expect(await eventually { one.detail?.session.id == Self.session && two.detail?.session.id == Self.otherSession })
        #expect(one.detail?.session.id == Self.session)
        #expect(two.detail?.session.id == Self.otherSession)

        two.close()

        #expect(await eventually { two.detail == nil })
        try? await Task.sleep(for: .milliseconds(300))
        #expect(one.detail?.session.id == Self.session)
        #expect(one.note == .missing(.none))
    }

    // MARK: a pass reaches every 강의 상세 open (#16 PR8d re-review row 1)

    static let firstNote = "4d5e6f70-8a9b-4c0d-9e1f-2a3b4c5d6e7f"
    static let newerNote = "5e6f7081-9a0b-4d1e-8f2a-3b4c5d6e7f80"

    /// A lecture note of the first session; its body is not fetched here.
    static func note(_ id: String, at createdAt: String, rev: Int64) -> Change {
        change(.artifact, id, rev, [
            "id": .string(id), "artifact_type": .string("lecture_note"), "subject_ref": .string("item:\(session)"),
            "job_key": .string("lecture_note:\(session)"), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(pdf), "created_at": .string(createdAt),
        ])
    }

    /// Only AppServices.reload, as after a pass: no view and no reload of the detail by hand.
    @Test func aPassThatDeletesTheOpenSessionLeavesItsDetailGone() async throws {
        try pullSessions()
        let services = AppServices(parts: parts)
        let detail = services.lectures.detailScreen()
        detail.open(session: Self.session)
        #expect(await eventually { detail.note == .missing(.none) })

        try pull([Change(entity: .item, id: Self.session, rev: 4, deleted: true)])
        services.reload()

        #expect(await eventually { detail.note == .gone }, "\(String(describing: detail.note))")
        #expect(detail.detail == nil)
    }

    @Test func aPassThatBringsANewerNoteShowsItInTheOpenDetail() async throws {
        try pullSessions()
        try pull([Self.note(Self.firstNote, at: "2026-03-16T01:00:00.000Z", rev: 4)])
        let services = AppServices(parts: parts)
        let detail = services.lectures.detailScreen()
        detail.open(session: Self.session)
        #expect(await eventually { detail.detail?.current?.id == Self.firstNote })

        try pull([Self.note(Self.newerNote, at: "2026-03-16T05:00:00.000Z", rev: 5)])
        services.reload()

        #expect(await eventually { detail.detail?.current?.id == Self.newerNote },
                "\(String(describing: detail.detail?.current?.id))")
        #expect(detail.detail?.previous.map(\.id) == [Self.firstNote])
    }

    // MARK: playing a copy without an extension (decision 10)

    /// A short AAC recording made as the test runs, saved as the copies are: named by its sha256, no extension.
    func copyWithoutExtension(seconds: Int = 1) throws -> URL {
        let data = UITestHub.recordingData(seconds: seconds)
        try #require(!data.isEmpty)
        let file = directory.appending(path: String(repeating: "9", count: 64), directoryHint: .notDirectory)
        try data.write(to: file)
        return file
    }

    /// The first AVPlayer of a process takes up to tens of seconds to be ready on a fresh CI simulator (#173).
    static let mediaWarmUp: Task<Void, Never> = Task { @MainActor in
        let started = ContinuousClock.now
        let data = UITestHub.recordingData(seconds: 1)
        let file = FileManager.default.temporaryDirectory.appending(path: "warm-up-\(UUID().uuidString)", directoryHint: .notDirectory)
        defer { try? FileManager.default.removeItem(at: file) }
        guard !data.isEmpty, (try? data.write(to: file)) != nil else {
            Issue.record("the media warm-up could not write its recording")
            return
        }
        let player = MediaPane.player(file: file, mediaType: "audio/mp4")
        while player.currentItem?.status == .unknown, ContinuousClock.now - started < .seconds(120) {
            try? await Task.sleep(for: .milliseconds(50))
        }
        let elapsed = ContinuousClock.now - started
        let seconds = String(format: "%.3f", Double(elapsed.components.seconds) + Double(elapsed.components.attoseconds) / 1e18)
        print("media warm-up: \(seconds) s")
        if player.currentItem?.status != .readyToPlay {
            Issue.record("the media warm-up ended \(String(describing: player.currentItem?.status)) after \(seconds) s: \(String(describing: player.currentItem?.error))")
        }
    }

    @Test func aRecordingCopyWithoutAnExtensionIsReadyToPlayByItsMediaType() async throws {
        await Self.mediaWarmUp.value
        let player = MediaPane.player(file: try copyWithoutExtension(), mediaType: "audio/mp4")

        #expect(await eventually { player.currentItem?.status == .readyToPlay })
        #expect(player.currentItem?.status != .failed, "\(String(describing: player.currentItem?.error))")
    }

    /// #16 PR8d review row 1, #239 decision 9: the player itself is where a load at an offset puts it, not only the mark,
    /// and silent; a line tapped plays from there.
    @Test func aLoadAtAnOffsetIsSilentThereAndALineTappedPlays() async throws {
        await Self.mediaWarmUp.value
        let playback = Playback()
        playback.load(file: try copyWithoutExtension(seconds: 3), mediaType: "audio/mp4", at: 400)

        #expect(await eventually { playback.player?.currentItem?.status == .readyToPlay })
        #expect(await eventually { abs((playback.player?.currentTime().seconds ?? 0) - 0.4) < 0.05 },
                "at \(playback.player?.currentTime().seconds ?? -1)")
        #expect(playback.player?.rate == 0)
        #expect(playback.player?.timeControlStatus == .paused)

        playback.play(from: 200)

        #expect(playback.player?.rate == 1)
        #expect(await eventually { playback.follow(); return playback.shownMs > 450 },
                "at \(playback.player?.currentTime().seconds ?? -1), marked at \(playback.shownMs)")
    }

    /// The mark is at the line tapped at once, and a look at the player right after does not move it. A player that is ready
    /// names the place it was asked to go to at once, so this does not see whether the mark waits for the move to end:
    /// PlayheadTests does.
    @Test func aLineTappedIsMarkedAtOnceAndStaysSoWhileThePlayerGoesThere() async throws {
        await Self.mediaWarmUp.value
        let playback = Playback()
        playback.load(file: try copyWithoutExtension(seconds: 3), mediaType: "audio/mp4", at: 400)
        #expect(playback.shownMs == 400)
        #expect(await eventually { playback.player?.currentItem?.status == .readyToPlay })
        #expect(await eventually { abs((playback.player?.currentTime().seconds ?? 0) - 0.4) < 0.05 },
                "at \(playback.player?.currentTime().seconds ?? -1)")

        playback.play(from: 2000)

        #expect(playback.shownMs == 2000)
        #expect(playback.player?.rate == 1)
        playback.follow()
        #expect(playback.shownMs == 2000)
    }
}
