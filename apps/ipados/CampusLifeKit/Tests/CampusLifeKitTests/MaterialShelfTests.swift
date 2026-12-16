import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The shelf the browse screen shows: what each file opens (decision 11 through currentArtifact), and the course and
/// lecture session it is about.
struct MaterialShelfTests {
    static let pptx = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    static let course = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
    static let otherCourse = "7ba7b810-9dad-41d1-80b4-00c04fd430c9"
    static let term = "5ba7b810-9dad-41d1-80b4-00c04fd430c7"
    static let session = "16fd2706-8baf-433b-82eb-8c7fada847da"

    static func sha(_ digit: Character) -> String {
        String(repeating: digit, count: 64)
    }

    static func row(_ entity: String, _ id: String, _ data: [String: JSONValue]) throws -> CachedRow {
        CachedRow(entity: entity, id: id, rev: 1, data: String(decoding: try WireJSON.encode(data), as: UTF8.self))
    }

    static func capture(_ id: String, at createdAt: String) throws -> CachedRow {
        try row("capture", id, [
            "id": .string(id), "device_id": .string("16fd2706-8baf-433b-82eb-8c7fada847db"),
            "created_at": .string(createdAt), "origin": .object(["type": .string("import")]),
        ])
    }

    static func attachment(
        _ id: String, capture: String, blob: Character, name: String, detected: String? = Material.pdf, role: String = "file",
        seq: Int64? = nil
    ) throws -> CachedRow {
        var data: [String: JSONValue] = [
            "id": .string(id), "capture_id": .string(capture), "blob_sha256": .string(sha(blob)), "role": .string(role),
            "original_filename": .string(name), "cloud_policy": .string("local_only"),
        ]
        data["detected_mime"] = detected.map(JSONValue.string)
        data["seq"] = seq.map(JSONValue.integer)
        return try row("attachment", id, data)
    }

    static func artifact(
        _ id: String, type: String = "rendition", of blob: Character, content: Character, at createdAt: String
    ) throws -> CachedRow {
        try row("artifact", id, [
            "id": .string(id), "artifact_type": .string(type), "subject_ref": .string("blob:\(sha(blob))"),
            "job_key": .string(sha("0")), "pipeline_version": .string("libreoffice-1_24.2"),
            "input_hashes": .array([.string(sha(blob))]), "content_blob": .string(sha(content)), "created_at": .string(createdAt),
        ])
    }

    static func item(_ id: String, kind: String, title: String, fields: [String: JSONValue] = [:], deleted: Bool = false) throws -> CachedRow {
        var data: [String: JSONValue] = [
            "id": .string(id), "kind": .string(kind), "schema_version": .integer(1), "title": .string(title),
            "fields": .object(fields), "rev": .integer(1),
        ]
        if deleted { data["deleted_at"] = .string("2026-03-05T00:00:00.000Z") }
        return try row("item", id, data)
    }

    static func relation(_ from: String, _ to: String, type: String = "about") throws -> CachedRow {
        let id = "\(from)|\(type)|\(to)"
        return try row("relation", id, ["id": .string(id), "from": .string(from), "type": .string(type), "to": .string(to)])
    }

    static func day(_ date: String) -> JSONValue {
        .object(["date": .string(date), "tz": .string("Asia/Seoul")])
    }

    static let c1 = "00000000-0000-4000-8000-000000000011"
    static let c2 = "00000000-0000-4000-8000-000000000012"
    static let c3 = "00000000-0000-4000-8000-000000000013"
    static let a1 = "00000000-0000-4000-8000-000000000021"
    static let a2 = "00000000-0000-4000-8000-000000000022"
    static let a3 = "00000000-0000-4000-8000-000000000023"

    // MARK: what opens

    @Test func anOfficeFileOpensItsCurrentRenditionTheOneWithTheGreatestCreatedAtAndId() throws {
        let shelf = MaterialShelf.of([
            try Self.capture(Self.c1, at: "2026-03-02T00:30:00.000Z"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차 트리.pptx", detected: Self.pptx),
            try Self.artifact("00000000-0000-4000-8000-000000000102", of: "1", content: "b", at: "2026-03-03T01:10:00.000Z"),
            try Self.artifact("00000000-0000-4000-8000-000000000101", of: "1", content: "a", at: "2026-03-02T01:10:00.000Z"),
            try Self.artifact("00000000-0000-4000-8000-000000000103", of: "1", content: "c", at: "2026-03-03T01:10:00.000Z"),
        ])

        let entry = try #require(shelf.unfiled.first)
        guard case .rendition(_, let blob) = entry.material else {
            Issue.record("\(entry.material)")
            return
        }
        #expect(blob == Self.sha("c"))
    }

    @Test func aFileTheHubHasNotIdentifiedIsBeingIdentified() throws {
        let shelf = MaterialShelf.of([
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "자료.pptx", detected: nil),
        ])

        #expect(shelf.unfiled.map(\.material) == [.identifying])
    }

    @Test func anOfficeFileWithoutARenditionHasNoneAndAPdfOpensItself() throws {
        let shelf = MaterialShelf.of([
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차.pptx", detected: Self.pptx),
            try Self.attachment(Self.a2, capture: Self.c1, blob: "2", name: "4주차.pdf"),
            try Self.attachment(Self.a3, capture: Self.c1, blob: "3", name: "사진.jpg", detected: "image/jpeg"),
        ])

        #expect(Set(shelf.unfiled.map(\.material)) == [.noRendition, .original(blob: Self.sha("2")), .unsupported])
    }

    @Test func aRecordingSegmentAndAPhotoAreNotMaterial() throws {
        let shelf = MaterialShelf.of([
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "seg.m4a", detected: "audio/mp4", role: "audio_segment", seq: 0),
            try Self.attachment(Self.a2, capture: Self.c1, blob: "2", name: "board.jpg", detected: "image/jpeg", role: "photo"),
        ])

        #expect(shelf == .empty)
    }

    // MARK: by course

    @Test func aFileAboutACourseShowsUnderThatCourseWithItsTerm() throws {
        let shelf = MaterialShelf.of([
            try Self.item(Self.term, kind: "term", title: "2026 1학기"),
            try Self.item(Self.course, kind: "course", title: "자료구조", fields: ["term_id": .string(Self.term)]),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "강의계획서.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.course)"),
        ])

        #expect(shelf.courses.map(\.title) == ["자료구조"])
        #expect(shelf.courses.first?.term == "2026 1학기")
        #expect(shelf.courses.first?.entries.map(\.id) == [Self.a1])
        #expect(shelf.unfiled.isEmpty)
    }

    @Test func aCaptureAboutALectureSessionShowsItsFilesUnderTheSessionsCourse() throws {
        let shelf = MaterialShelf.of([
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try Self.item(Self.session, kind: "lecture_session", title: "4주차", fields: ["course_id": .string(Self.course), "date": Self.day("2026-03-23")]),
            try Self.capture(Self.c1, at: "2026-03-23T00:30:00.000Z"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차.pdf"),
            try Self.relation("capture:\(Self.c1)", "item:\(Self.session)"),
        ])

        let entry = try #require(shelf.courses.first?.entries.first)
        #expect(entry.id == Self.a1)
        #expect(entry.session == MaterialShelf.Session(id: Self.session, title: "4주차", date: "2026-03-23"))
    }

    @Test func withinACourseTheLatestSessionsFilesComeFirstWhateverTheCaptureDates() throws {
        let earlier = "16fd2706-8baf-433b-82eb-8c7fada847db"
        let shelf = MaterialShelf.of([
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try Self.item(earlier, kind: "lecture_session", title: "3주차", fields: ["course_id": .string(Self.course), "date": Self.day("2026-03-16")]),
            try Self.item(Self.session, kind: "lecture_session", title: "4주차", fields: ["course_id": .string(Self.course), "date": Self.day("2026-03-23")]),
            try Self.capture(Self.c1, at: "2026-03-30T00:00:00.000Z"),
            try Self.capture(Self.c2, at: "2026-03-24T00:00:00.000Z"),
            try Self.capture(Self.c3, at: "2026-04-06T00:00:00.000Z"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "3주차.pdf"),
            try Self.attachment(Self.a2, capture: Self.c2, blob: "2", name: "4주차.pdf"),
            try Self.attachment(Self.a3, capture: Self.c3, blob: "3", name: "계획서.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(earlier)"),
            try Self.relation("attachment:\(Self.a2)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a3)", "item:\(Self.course)"),
        ])

        #expect(shelf.courses.first?.entries.map(\.id) == [Self.a2, Self.a1, Self.a3])
    }

    @Test func aSessionWhoseCourseIsNotCachedStillHasItsFilesInItsLectureDetail() throws {
        let rows = [
            try Self.item(Self.session, kind: "lecture_session", title: "4주차", fields: ["course_id": .string(Self.course), "date": Self.day("2026-03-23")]),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
        ]

        let detail = try #require(Lectures.detail(Self.session, in: rows))
        #expect(detail.materials.map(\.id) == [Self.a1])
        #expect(detail.materials.first?.session?.date == "2026-03-23")
    }

    static let missingCourse = "8ba7b810-9dad-41d1-80b4-00c04fd430ca"
    static let earlierSession = "16fd2706-8baf-433b-82eb-8c7fada847db"
    static let thirdSession = "16fd2706-8baf-433b-82eb-8c7fada847dc"

    static func lecture(_ id: String, _ title: String, course: String = course, date: String = "2026-03-23") throws -> CachedRow {
        try item(id, kind: "lecture_session", title: title, fields: ["course_id": .string(course), "date": day(date)])
    }

    func materialIDs(_ session: String, in rows: [CachedRow]) throws -> [String] {
        try #require(Lectures.detail(session, in: rows)).materials.map(\.id)
    }

    @Test func aFileAboutTwoSessionsWhoseCourseIsNotCachedIsUnfiledOnceAndInBothLectureDetails() throws {
        let rows = [
            try Self.lecture(Self.session, "4주차"),
            try Self.lecture(Self.earlierSession, "3주차", date: "2026-03-16"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.earlierSession)"),
        ]

        #expect(MaterialShelf.of(rows).unfiled.map(\.id) == [Self.a1])
        #expect(try materialIDs(Self.session, in: rows) == [Self.a1])
        #expect(try materialIDs(Self.earlierSession, in: rows) == [Self.a1])
    }

    @Test func twoRelationsToOneSessionWhoseCourseIsNotCachedShowTheFileOnce() throws {
        let shelf = MaterialShelf.of([
            try Self.lecture(Self.session, "4주차"),
            try Self.capture(Self.c1, at: "2026-03-23T00:30:00.000Z"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차.pdf"),
            try Self.relation("capture:\(Self.c1)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
        ])

        #expect(shelf.unfiled.map(\.id) == [Self.a1])
    }

    @Test func aFileAboutTwoSessionsOfACachedCourseIsInTheCourseOnceAndInBothLectureDetails() throws {
        let rows = [
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try Self.lecture(Self.session, "4주차"),
            try Self.lecture(Self.earlierSession, "3주차", date: "2026-03-16"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.earlierSession)"),
        ]

        let shelf = MaterialShelf.of(rows)
        #expect(shelf.courses.first?.entries.map(\.id) == [Self.a1])
        #expect(shelf.unfiled.isEmpty)
        #expect(try materialIDs(Self.session, in: rows) == [Self.a1])
        #expect(try materialIDs(Self.earlierSession, in: rows) == [Self.a1])
    }

    @Test func aFileOfACachedCourseAboutASessionWhoseCourseIsNotCachedStaysInItsCourseAndIsInTheLectureDetail() throws {
        let rows = [
            try Self.item(Self.otherCourse, kind: "course", title: "알고리즘"),
            try Self.lecture(Self.session, "4주차"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.otherCourse)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
        ]

        let shelf = MaterialShelf.of(rows)
        #expect(shelf.courses.map(\.id) == [Self.otherCourse])
        #expect(shelf.courses.first?.entries.map(\.id) == [Self.a1])
        #expect(shelf.unfiled.isEmpty)
        #expect(try materialIDs(Self.session, in: rows) == [Self.a1])
    }

    @Test func aFileInTwoCourseGroupsIsOneRowInTheLectureDetailOfASessionItIsAbout() throws {
        let rows = [
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try Self.item(Self.otherCourse, kind: "course", title: "알고리즘"),
            try Self.lecture(Self.session, "4주차", course: Self.missingCourse),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.course)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.otherCourse)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
        ]

        #expect(MaterialShelf.of(rows).courses.map { $0.entries.map(\.id) } == [[Self.a1], [Self.a1]])
        #expect(try materialIDs(Self.session, in: rows) == [Self.a1])
    }

    @Test func aSessionDateThatIsNotALocalDateIsNoDateOnTheShelf() throws {
        func sessionRow(_ id: String, _ date: JSONValue?) throws -> CachedRow {
            var fields: [String: JSONValue] = ["course_id": .string(Self.course)]
            if let date { fields["date"] = date }
            return try Self.item(id, kind: "lecture_session", title: "세션", fields: fields)
        }
        let shelf = MaterialShelf.of([
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try sessionRow(Self.session, .string("2026-03-23")),
            try sessionRow(Self.earlierSession, .null),
            try sessionRow(Self.thirdSession, nil),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "1.pdf"),
            try Self.attachment(Self.a2, capture: Self.c2, blob: "2", name: "2.pdf"),
            try Self.attachment(Self.a3, capture: Self.c3, blob: "3", name: "3.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a2)", "item:\(Self.earlierSession)"),
            try Self.relation("attachment:\(Self.a3)", "item:\(Self.thirdSession)"),
        ])

        let entries = try #require(shelf.courses.first?.entries)
        #expect(entries.count == 3)
        #expect(entries.allSatisfy { $0.session != nil && $0.session?.date == nil })
    }

    @Test func aFileKnowsEverySessionItIsAboutOnceAndTheLatestFirst() throws {
        let shelf = MaterialShelf.of([
            try Self.lecture(Self.earlierSession, "3주차", date: "2026-03-16"),
            try Self.lecture(Self.thirdSession, "2주차", date: "2026-03-09"),
            try Self.lecture(Self.session, "4주차"),
            try Self.capture(Self.c1, at: "2026-03-23T00:30:00.000Z"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.earlierSession)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.thirdSession)"),
            try Self.relation("capture:\(Self.c1)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
        ])

        let entry = try #require(shelf.unfiled.first)
        #expect(entry.sessions.map(\.id) == [Self.session, Self.earlierSession, Self.thirdSession])
        #expect(entry.session?.id == Self.session)
    }

    @Test func aFileAboutNoCourseIsUnfiledAndOneAboutTwoShowsUnderEach() throws {
        let shelf = MaterialShelf.of([
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try Self.item(Self.otherCourse, kind: "course", title: "알고리즘"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.attachment(Self.a2, capture: Self.c2, blob: "2", name: "기타.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.course)"),
            try Self.relation("item:\(Self.otherCourse)", "attachment:\(Self.a1)", type: "evidence"),
        ])

        #expect(shelf.courses.map(\.title) == ["알고리즘", "자료구조"])
        #expect(shelf.courses.map { $0.entries.map(\.id) } == [[Self.a1], [Self.a1]])
        #expect(shelf.unfiled.map(\.id) == [Self.a2])
    }

    @Test func aDeletedCourseDoesNotShowAndItsFilesAreUnfiled() throws {
        let shelf = MaterialShelf.of([
            try Self.item(Self.course, kind: "course", title: "자료구조", deleted: true),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "강의.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.course)"),
        ])

        #expect(shelf.courses.isEmpty)
        #expect(shelf.unfiled.map(\.id) == [Self.a1])
    }

    @Test func newestCaptureFirstAndAFileWhoseCaptureIsNotCachedAfterTheRest() throws {
        let shelf = MaterialShelf.of([
            try Self.capture(Self.c1, at: "2026-03-02T00:30:00.000Z"),
            try Self.capture(Self.c2, at: "2026-03-09T00:30:00.000Z"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "1주차.pdf"),
            try Self.attachment(Self.a2, capture: Self.c2, blob: "2", name: "2주차.pdf"),
            try Self.attachment(Self.a3, capture: Self.c3, blob: "3", name: "모름.pdf"),
        ])

        #expect(shelf.unfiled.map(\.id) == [Self.a2, Self.a1, Self.a3])
    }

    @Test func aRowThisBuildCannotReadIsLeftOutAndTheRestStillShow() throws {
        let shelf = MaterialShelf.of([
            CachedRow(entity: "attachment", id: Self.a1, rev: 1, data: "{\"id\": 3}"),
            try Self.attachment(Self.a2, capture: Self.c1, blob: "2", name: "2주차.pdf"),
        ])

        #expect(shelf.unfiled.map(\.id) == [Self.a2])
    }

    // MARK: a cited Blob, a body, a recording

    @Test func aCitedRenditionIsNamedAfterTheFileItWasMadeFromAndIsAPdf() throws {
        let rows = [
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차 트리.pptx", detected: Self.pptx),
            try Self.artifact("00000000-0000-4000-8000-000000000101", of: "1", content: "a", at: "2026-03-02T01:10:00.000Z"),
        ]

        #expect(MaterialShelf.named(Self.sha("a"), in: rows) == MaterialShelf.Named(name: "4주차 트리.pptx", mediaType: Material.pdf))
        #expect(MaterialShelf.named(Self.sha("1"), in: rows) == MaterialShelf.Named(name: "4주차 트리.pptx", mediaType: Self.pptx))
        #expect(MaterialShelf.named(Self.sha("9"), in: rows) == MaterialShelf.Named(name: nil, mediaType: nil))
    }

    @Test func theTextOfAFileIsTheBodyOfItsCurrentExtraction() throws {
        let rows = [
            try Self.artifact("00000000-0000-4000-8000-000000000201", type: "extraction", of: "1", content: "d", at: "2026-03-02T01:10:00.000Z"),
            try Self.artifact("00000000-0000-4000-8000-000000000202", type: "extraction", of: "1", content: "e", at: "2026-03-04T01:10:00.000Z"),
            try Self.artifact("00000000-0000-4000-8000-000000000203", of: "1", content: "f", at: "2026-03-05T01:10:00.000Z"),
        ]

        #expect(MaterialShelf.extraction(of: Self.sha("1"), in: rows) == Self.sha("e"))
        #expect(MaterialShelf.extraction(of: Self.sha("2"), in: rows) == nil)
    }

    @Test func aRecordingIsItsCapturesTimelineAndItsSegmentsInSeqOrder() throws {
        var capture = try WireJSON.decode([String: JSONValue].self, from: Data(try Self.capture(Self.c1, at: "2026-03-02T00:30:00.000Z").data.utf8))
        let timeline: JSONValue = .object([
            "boot_id": .string("b-1"), "anchors": .array([]),
            "events": .array([
                .object(["type": .string("start"), "mono_ns": .integer(0), "media_pos_ms": .integer(0)]),
                .object(["type": .string("segment_open"), "mono_ns": .integer(600_000_000_000), "media_pos_ms": .integer(600_000)]),
                .object(["type": .string("stop"), "mono_ns": .integer(1_200_000_000_000), "media_pos_ms": .integer(1_200_000)]),
            ]),
        ])
        capture["timeline"] = timeline
        let rows = [
            try Self.row("capture", Self.c1, capture),
            try Self.attachment(Self.a2, capture: Self.c1, blob: "2", name: "seg1.m4a", detected: "audio/mp4", role: "audio_segment", seq: 1),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "seg0.m4a", detected: "audio/mp4", role: "audio_segment", seq: 0),
            try Self.attachment(Self.a3, capture: Self.c1, blob: "3", name: "board.jpg", detected: "image/jpeg", role: "photo"),
        ]

        let recording = try #require(MaterialShelf.recording(Self.c1, in: rows))

        #expect(recording.segments == [0: Self.sha("1"), 1: Self.sha("2")])
        #expect(recording.timeline?.segmentStarts(segments: 2) == [0, 600_000])
    }

    // MARK: Blob names from the Hub

    @Test func aRenditionWhoseContentIsNotASHA256OpensNoRendition() throws {
        let shelf = MaterialShelf.of([
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "4주차 트리.pptx", detected: Self.pptx),
            try Self.row("artifact", "00000000-0000-4000-8000-000000000101", [
                "id": .string("00000000-0000-4000-8000-000000000101"), "artifact_type": .string("rendition"),
                "subject_ref": .string("blob:\(Self.sha("1"))"), "job_key": .string(Self.sha("0")),
                "pipeline_version": .string("libreoffice-1_24.2"), "input_hashes": .array([.string(Self.sha("1"))]),
                "content_blob": .string("../\(Self.sha("a").prefix(61))"), "created_at": .string("2026-03-02T01:10:00.000Z"),
            ]),
        ])

        #expect(shelf.unfiled.map(\.material) == [.noRendition])
        #expect(shelf.unfiled.first?.viewedBlob == nil)
    }

    @Test func aPdfWhoseBlobIsNotASHA256IsNotOpened() throws {
        let shelf = MaterialShelf.of([
            try Self.row("attachment", Self.a1, [
                "id": .string(Self.a1), "capture_id": .string(Self.c1), "blob_sha256": .string("ABC"), "role": .string("file"),
                "original_filename": .string("강의.pdf"), "detected_mime": .string(Material.pdf), "cloud_policy": .string("local_only"),
            ]),
        ])

        #expect(shelf.unfiled.map(\.material) == [.unsupported])
        #expect(shelf.unfiled.first?.viewedBlob == nil)
    }

    // MARK: what a scene opens again (decision 15)

    @Test func theSceneOpensAgainTheFileUnderTheCourseItWasOpenedFrom() throws {
        let shelf = MaterialShelf.of([
            try Self.item(Self.course, kind: "course", title: "자료구조"),
            try Self.item(Self.otherCourse, kind: "course", title: "알고리즘"),
            try Self.item(Self.session, kind: "lecture_session", title: "4주차", fields: ["course_id": .string(Self.course), "date": Self.day("2026-03-23")]),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.session)"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.otherCourse)"),
        ])

        #expect(shelf.entry(Self.a1, under: Self.course)?.session?.id == Self.session)
        #expect(shelf.entry(Self.a1, under: Self.otherCourse)?.session == nil)
        #expect(shelf.entry(Self.a1, under: Self.otherCourse)?.id == Self.a1)
    }

    @Test func theSceneOpensAgainAFileThatMovedToAnotherCourseOrIsGoneNot() throws {
        let shelf = MaterialShelf.of([
            try Self.item(Self.otherCourse, kind: "course", title: "알고리즘"),
            try Self.attachment(Self.a1, capture: Self.c1, blob: "1", name: "공통.pdf"),
            try Self.attachment(Self.a2, capture: Self.c2, blob: "2", name: "기타.pdf"),
            try Self.relation("attachment:\(Self.a1)", "item:\(Self.otherCourse)"),
        ])

        #expect(shelf.entry(Self.a1, under: Self.course)?.id == Self.a1)
        #expect(shelf.entry(Self.a2, under: nil)?.id == Self.a2)
        #expect(shelf.entry(Self.a3, under: nil) == nil)
    }
}
