import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The lecture sessions by course and what "강의 상세" shows of one (#16 PR8d decisions 1, 6, 9 and 11): the current
/// note by Wire currentArtifact, the earlier ones, the notes forked from them and whether a newer note came since, the
/// session's files and recordings.
struct LecturesTests {
    typealias Rows = MaterialShelfTests

    static let course = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
    static let other = "7ba7b810-9dad-41d1-80b4-00c04fd430c9"
    static let s1 = "00000000-0000-4000-8000-000000000101"
    static let s2 = "00000000-0000-4000-8000-000000000102"
    static let s3 = "00000000-0000-4000-8000-000000000103"
    static let s4 = "00000000-0000-4000-8000-000000000104"
    static let n1 = "00000000-0000-4000-8000-000000000201"
    static let n2 = "00000000-0000-4000-8000-000000000202"
    static let n3 = "00000000-0000-4000-8000-000000000203"

    static func session(_ id: String, _ title: String, course: String = course, date: String?, deleted: Bool = false) throws -> CachedRow {
        var fields: [String: JSONValue] = ["course_id": .string(course)]
        fields["date"] = date.map { .object(["date": .string($0), "tz": .string("Asia/Seoul")]) }
        return try Rows.item(id, kind: "lecture_session", title: title, fields: fields, deleted: deleted)
    }

    static func note(_ id: String, of session: String, content: Character, at createdAt: String) throws -> CachedRow {
        try Rows.row("artifact", id, [
            "id": .string(id), "artifact_type": .string("lecture_note"), "subject_ref": .string("item:\(session)"),
            "job_key": .string("lecture_note:\(session)"), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(Rows.sha(content)), "created_at": .string(createdAt),
        ])
    }

    static func fork(_ id: String, from artifact: String, title: String = "가져온 노트", deleted: Bool = false) throws -> CachedRow {
        try Rows.item(id, kind: "note", title: title, fields: ["forked_from_artifact": .string(artifact)], deleted: deleted)
    }

    // MARK: Lectures.of

    @Test func sessionsAreByCourseTheLatestDateFirstADeletedOneLeftOut() throws {
        let courses = Lectures.of([
            try Rows.item(Self.course, kind: "course", title: "자료구조"),
            try Rows.item(Self.other, kind: "course", title: "알고리즘"),
            try Self.session(Self.s1, "2주차", date: "2026-03-09"),
            try Self.session(Self.s2, "3주차", date: "2026-03-16"),
            try Self.session(Self.s3, "날짜 모름", date: nil),
            try Self.session(Self.s4, "지운 주차", date: "2026-03-23", deleted: true),
            try Self.session("00000000-0000-4000-8000-000000000105", "1주차", course: Self.other, date: "2026-03-02"),
            try Rows.item("00000000-0000-4000-8000-000000000106", kind: "note", title: "노트"),
        ])

        #expect(courses.map(\.title) == ["알고리즘", "자료구조"])
        try #require(courses.count == 2)
        #expect(courses[1].sessions.map(\.title) == ["3주차", "2주차", "날짜 모름"])
        #expect(courses[1].sessions.map(\.date) == ["2026-03-16", "2026-03-09", nil])
    }

    @Test func sessionsWhoseCourseIsNotCachedComeLastWithoutATitle() throws {
        let courses = Lectures.of([
            try Rows.item(Self.course, kind: "course", title: "자료구조"),
            try Self.session(Self.s1, "2주차", date: "2026-03-09"),
            try Self.session(Self.s2, "고아", course: Self.other, date: "2026-03-16"),
        ])

        #expect(courses.map(\.title) == ["자료구조", nil])
        try #require(courses.count == 2)
        #expect(courses[1].sessions.map(\.id) == [Self.s2])
    }

    // MARK: the session's note

    @Test func theCurrentNoteIsTheLatestByCreatedAtAndIdTheRestAreEarlier() throws {
        let rows = [
            try Self.session(Self.s1, "2주차", date: "2026-03-09"),
            try Self.note(Self.n1, of: Self.s1, content: "1", at: "2026-03-09T01:00:00.000Z"),
            try Self.note(Self.n3, of: Self.s1, content: "3", at: "2026-03-09T02:00:00.000Z"),
            try Self.note(Self.n2, of: Self.s1, content: "2", at: "2026-03-09T02:00:00.000Z"),
            try Self.note("00000000-0000-4000-8000-000000000204", of: Self.s2, content: "4", at: "2026-03-10T00:00:00.000Z"),
        ]

        let detail = try #require(Lectures.detail(Self.s1, in: rows))

        #expect(detail.current?.id == Self.n3)
        #expect(detail.current?.body == Rows.sha("3"))
        #expect(detail.previous.map(\.id) == [Self.n2, Self.n1])
    }

    @Test func aNewerNoteReplacesTheCurrentOne() throws {
        var rows = [
            try Self.session(Self.s1, "2주차", date: "2026-03-09"),
            try Self.note(Self.n1, of: Self.s1, content: "1", at: "2026-03-09T01:00:00.000Z"),
        ]
        #expect(Lectures.detail(Self.s1, in: rows)?.current?.id == Self.n1)

        rows.append(try Self.note(Self.n2, of: Self.s1, content: "2", at: "2026-03-09T03:00:00.000Z"))

        #expect(Lectures.detail(Self.s1, in: rows)?.current?.id == Self.n2)
        #expect(Lectures.detail(Self.s1, in: rows)?.previous.map(\.id) == [Self.n1])
    }

    @Test func whenTheCurrentNoteGoesTheEarlierOneIsCurrentAndWithBothGoneThereIsNone() throws {
        // A deleted Artifact leaves the cache (its tombstone removes the row), so the rows are those still held.
        let session = try Self.session(Self.s1, "2주차", date: nil)
        let earlier = try Self.note(Self.n1, of: Self.s1, content: "1", at: "2026-03-09T01:00:00.000Z")
        let current = try Self.note(Self.n2, of: Self.s1, content: "2", at: "2026-03-09T02:00:00.000Z")
        #expect(Lectures.detail(Self.s1, in: [session, earlier, current])?.current?.id == Self.n2)

        let one = try #require(Lectures.detail(Self.s1, in: [session, earlier]))
        #expect(one.current?.id == Self.n1)
        #expect(one.previous.isEmpty)

        let none = try #require(Lectures.detail(Self.s1, in: [session]))
        #expect(none.current == nil)
        #expect(none.previous.isEmpty)
        #expect(none.status == NoteStatus.none)
    }

    @Test func aDeletedSessionHasNoDetail() throws {
        #expect(Lectures.detail(Self.s1, in: [try Self.session(Self.s1, "2주차", date: nil, deleted: true)]) == nil)
        #expect(Lectures.detail(Self.s1, in: []) == nil)
        #expect(Lectures.detail(Self.n1, in: [try Self.fork(Self.n1, from: Self.n2)]) == nil)
    }

    @Test func theStatusIsTheSessionsProcessingSummary() throws {
        var session = try Self.session(Self.s1, "2주차", date: nil)
        var data = try WireJSON.decode([String: JSONValue].self, from: Data(session.data.utf8))
        data["processing_summary"] = .object(LectureNoteTests.summary(["blocked": 1], reasons: ["not_set_up": 1]))
        session = try Rows.row("item", Self.s1, data)

        #expect(Lectures.detail(Self.s1, in: [session])?.status == .blocked(["not_set_up"]))
        let noted = [session, try Self.note(Self.n1, of: Self.s1, content: "1", at: "2026-03-09T01:00:00.000Z")]
        #expect(Lectures.detail(Self.s1, in: noted)?.status == NoteStatus.none)
    }

    // MARK: forks (decision 11)

    @Test func theNotesForkedFromTheSessionsNotesAreListedADeletedOneLeftOut() throws {
        let rows = [
            try Self.session(Self.s1, "2주차", date: nil),
            try Self.note(Self.n1, of: Self.s1, content: "1", at: "2026-03-09T01:00:00.000Z"),
            try Self.fork("00000000-0000-4000-8000-000000000301", from: Self.n1, title: "내 정리"),
            try Self.fork("00000000-0000-4000-8000-000000000302", from: Self.n1, title: "지운 정리", deleted: true),
            try Self.fork("00000000-0000-4000-8000-000000000303", from: "00000000-0000-4000-8000-000000000999", title: "다른 세션"),
        ]

        #expect(Lectures.detail(Self.s1, in: rows)?.forks.map(\.title) == ["내 정리"])
    }

    @Test func aForkHasANewerVersionOnlyWhenTheSessionsCurrentNoteIsAnotherOne() throws {
        let forkOfOld = "00000000-0000-4000-8000-000000000301"
        let forkOfCurrent = "00000000-0000-4000-8000-000000000302"
        let unrelated = "00000000-0000-4000-8000-000000000303"
        let rows = [
            try Self.session(Self.s1, "2주차", date: nil),
            try Self.note(Self.n1, of: Self.s1, content: "1", at: "2026-03-09T01:00:00.000Z"),
            try Self.note(Self.n2, of: Self.s1, content: "2", at: "2026-03-09T02:00:00.000Z"),
            try Self.fork(forkOfOld, from: Self.n1),
            try Self.fork(forkOfCurrent, from: Self.n2),
            try Rows.item(unrelated, kind: "note", title: "그냥 노트"),
        ]

        let forks = Lectures.forks(rows)

        #expect(forks[forkOfOld] == Lectures.ForkOf(session: Self.s1, newer: true))
        #expect(forks[forkOfCurrent] == Lectures.ForkOf(session: Self.s1, newer: false))
        #expect(forks[unrelated] == nil)
    }

    // MARK: files and recordings

    @Test func theSessionsFilesAndRecordingsAreThoseAboutIt() throws {
        let c1 = "00000000-0000-4000-8000-000000000011"
        let c2 = "00000000-0000-4000-8000-000000000012"
        let rows = [
            try Rows.item(Self.course, kind: "course", title: "자료구조"),
            try Self.session(Self.s1, "2주차", date: nil),
            try Self.session(Self.s2, "3주차", date: nil),
            try Rows.capture(c1, at: "2026-03-09T00:00:00.000Z"),
            try Rows.capture(c2, at: "2026-03-08T00:00:00.000Z"),
            try Rows.attachment("00000000-0000-4000-8000-000000000021", capture: c1, blob: "1", name: "트리.pdf"),
            try Rows.attachment("00000000-0000-4000-8000-000000000022", capture: c1, blob: "2", name: "seg1.m4a", detected: "audio/mp4", role: "audio_segment", seq: 1),
            try Rows.attachment("00000000-0000-4000-8000-000000000023", capture: c1, blob: "3", name: "seg0.m4a", detected: "audio/mp4", role: "audio_segment", seq: 0),
            try Rows.attachment("00000000-0000-4000-8000-000000000024", capture: c2, blob: "4", name: "early.m4a", detected: "audio/mp4", role: "audio_segment", seq: 0),
            try Rows.attachment("00000000-0000-4000-8000-000000000025", capture: c2, blob: "5", name: "other.m4a", detected: "audio/mp4", role: "audio_segment", seq: 1),
            try Rows.relation("capture:\(c1)", "item:\(Self.s1)"),
            try Rows.relation("attachment:00000000-0000-4000-8000-000000000024", "item:\(Self.s1)"),
            try Rows.relation("attachment:00000000-0000-4000-8000-000000000025", "item:\(Self.s2)"),
        ]

        let detail = try #require(Lectures.detail(Self.s1, in: rows))

        #expect(detail.materials.map(\.attachment.originalFilename) == ["트리.pdf"])
        #expect(detail.recordings.map(\.blob) == [Rows.sha("4"), Rows.sha("3"), Rows.sha("2")])
        #expect(detail.recordings.map(\.mediaType) == ["audio/mp4", "audio/mp4", "audio/mp4"])
    }

    @Test func aSegmentsTranscriptIsItsCurrentOne() throws {
        let segment = Rows.sha("a")
        func transcript(_ id: String, content: Character, at createdAt: String) throws -> CachedRow {
            try Rows.row("artifact", id, [
                "id": .string(id), "artifact_type": .string("transcript"), "subject_ref": .string("blob:\(segment)"),
                "job_key": .string("transcript:\(segment)"), "pipeline_version": .string("1"), "input_hashes": .array([.string(segment)]),
                "content_blob": .string(Rows.sha(content)), "created_at": .string(createdAt),
            ])
        }
        let rows = [
            try transcript(Self.n1, content: "1", at: "2026-03-09T01:00:00.000Z"),
            try transcript(Self.n2, content: "2", at: "2026-03-09T02:00:00.000Z"),
        ]

        #expect(Lectures.transcript(of: segment, in: rows) == Rows.sha("2"))
        #expect(Lectures.transcript(of: Rows.sha("b"), in: rows) == nil)
    }
}
