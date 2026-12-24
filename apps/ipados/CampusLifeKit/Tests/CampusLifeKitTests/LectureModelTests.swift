import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// "강의" as the screens observe it (#16 PR8d decisions 8 and 12): the session open and its note fetched as it opens,
/// what shows when there is none or it does not open, and a read that ends after a later one began shows nothing; the
/// transcript of the recording open, read the same way (decision 7).
struct LectureModelTests {
    typealias Rows = MaterialShelfTests
    typealias Later = ShelfModelTests.Later

    let rig: MaterialRig

    init() throws {
        rig = try MaterialRig()
    }

    static let s1 = LecturesTests.s1
    static let s2 = LecturesTests.s2

    /// A lecture note of session whose body the Hub holds; its rows.
    func noted(_ session: String, _ id: String, text: String, at createdAt: String = "2026-03-09T01:00:00.000Z") throws -> CachedRow {
        let body = Data(#"{"blocks":[{"block_type":"paragraph","id":"p","refs":[],"text":"\#(text)"}],"v":1,"warnings":[{"code":"blocks_refused","payload":{"count":1}}]}"#.utf8)
        let content = FakeHub.digest(body)
        rig.hub.stored[content] = body
        return try Rows.row("artifact", id, [
            "id": .string(id), "artifact_type": .string("lecture_note"), "subject_ref": .string("item:\(session)"),
            "job_key": .string("lecture_note:\(session)"), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(content), "created_at": .string(createdAt),
        ])
    }

    func model(_ rows: [CachedRow], _ materials: MaterialFiles? = nil, run: @escaping (@escaping @Sendable () -> Void) -> Void) -> LectureModel {
        LectureModel(rows: { rows }, files: materials ?? rig.materials(), run: run)
    }

    static func now(_ run: @escaping @Sendable () -> Void) { run() }

    static func texts(_ reading: LectureModel.Reading?) -> [String]? {
        guard case .read(let shown)? = reading else { return nil }
        return shown.blocks.map { block in
            if case .paragraph(let text) = block.shape { return text }
            return "\(block.shape)"
        }
    }

    @Test func aSessionOpensWithItsCurrentNoteFetchedFromTheHub() throws {
        let rows = [
            try LecturesTests.session(Self.s1, "2주차", date: "2026-03-09"),
            try noted(Self.s1, LecturesTests.n1, text: "옛 노트"),
            try noted(Self.s1, LecturesTests.n2, text: "지금 노트", at: "2026-03-09T02:00:00.000Z"),
        ]
        let lectures = model(rows, run: Self.now)

        lectures.open(session: Self.s1)

        #expect(Self.texts(lectures.state.note) == ["지금 노트"])
        guard case .read(let shown)? = lectures.state.note else { return }
        #expect(shown.previous == false)
        #expect(shown.warnings == ["Hub가 읽지 못한 블록 1개를 뺐습니다."])
        #expect(lectures.state.detail?.session.id == Self.s1)
    }

    @Test func anEarlierNoteOpensMarkedAsEarlier() throws {
        let rows = [
            try LecturesTests.session(Self.s1, "2주차", date: nil),
            try noted(Self.s1, LecturesTests.n1, text: "옛 노트"),
            try noted(Self.s1, LecturesTests.n2, text: "지금 노트", at: "2026-03-09T02:00:00.000Z"),
        ]
        let lectures = model(rows, run: Self.now)

        lectures.open(session: Self.s1, note: LecturesTests.n1)

        #expect(Self.texts(lectures.state.note) == ["옛 노트"])
        guard case .read(let shown)? = lectures.state.note else { return }
        #expect(shown.previous)
    }

    @Test func aSessionWithoutANoteSaysWhatTheHubsJobsSay() throws {
        var data = try WireJSON.decode([String: JSONValue].self, from: Data(try LecturesTests.session(Self.s1, "2주차", date: nil).data.utf8))
        data["processing_summary"] = .object(LectureNoteTests.summary(["running": 1]))
        let lectures = model([try Rows.row("item", Self.s1, data)], run: Self.now)

        lectures.open(session: Self.s1)

        #expect(lectures.state.note == .missing(.making))
    }

    @Test func aBodyThatIsNoNoteIsUnreadableAndAFetchThatFailedSaysWhy() throws {
        let broken = Data("not a note".utf8)
        let content = FakeHub.digest(broken)
        rig.hub.stored[content] = broken
        let rows = [
            try LecturesTests.session(Self.s1, "2주차", date: nil),
            try Rows.row("artifact", LecturesTests.n1, [
                "id": .string(LecturesTests.n1), "artifact_type": .string("lecture_note"), "subject_ref": .string("item:\(Self.s1)"),
                "job_key": .string("k"), "pipeline_version": .string("1"), "input_hashes": .array([]),
                "content_blob": .string(content), "created_at": .string("2026-03-09T01:00:00.000Z"),
            ]),
        ]
        let lectures = model(rows, run: Self.now)
        lectures.open(session: Self.s1)
        #expect(lectures.state.note == .unreadable(nil))

        rig.paired.value = false
        let unpaired = model([try LecturesTests.session(Self.s2, "3주차", date: nil), try noted(Self.s2, LecturesTests.n2, text: "노트")], run: Self.now)
        unpaired.open(session: Self.s2)
        #expect(unpaired.state.note == .unreadable(.notPaired))
    }

    @Test func aSessionNoLongerCachedIsGone() throws {
        let lectures = model([try LecturesTests.session(Self.s1, "2주차", date: nil, deleted: true)], run: Self.now)

        lectures.open(session: Self.s1)

        #expect(lectures.state.note == .gone)
        #expect(lectures.state.detail == nil)
    }

    /// A pass reads the session open again quietly: one the Hub deleted meanwhile is gone, not the note it showed
    /// (#16 PR8d re-review row 1).
    @Test func aQuietReloadOfASessionDeletedMeanwhileEndsGone() throws {
        let rows = Box([try LecturesTests.session(Self.s1, "2주차", date: nil), try noted(Self.s1, LecturesTests.n1, text: "노트")])
        let lectures = LectureModel(rows: { rows.value }, files: rig.materials(), run: Self.now)
        lectures.open(session: Self.s1)
        #expect(Self.texts(lectures.state.note) == ["노트"])

        rows.value = [try LecturesTests.session(Self.s1, "2주차", date: nil, deleted: true)]
        lectures.reloadOpen()

        #expect(lectures.state.note == .gone)
        #expect(lectures.state.detail == nil)
    }

    @Test func theNoteOfAnEarlierSessionThatEndsLastDoesNotReplaceTheOneOpenNow() throws {
        let rows = [
            try LecturesTests.session(Self.s1, "2주차", date: nil), try noted(Self.s1, LecturesTests.n1, text: "앞 강의"),
            try LecturesTests.session(Self.s2, "3주차", date: nil), try noted(Self.s2, LecturesTests.n2, text: "지금 강의"),
        ]
        let later = Later()
        let lectures = model(rows, run: later.run)
        lectures.open(session: Self.s1)
        lectures.open(session: Self.s2)
        try #require(later.count == 2)

        later[1]()
        later[0]()

        #expect(Self.texts(lectures.state.note) == ["지금 강의"])
        #expect(lectures.state.detail?.session.id == Self.s2)
    }

    @Test func aSessionClosedBeforeItsNoteEndsShowsNothing() throws {
        let rows = [try LecturesTests.session(Self.s1, "2주차", date: nil), try noted(Self.s1, LecturesTests.n1, text: "닫은 강의")]
        let later = Later()
        let lectures = model(rows, run: later.run)
        lectures.open(session: Self.s1)
        try #require(later.count == 1)

        lectures.close()
        later[0]()

        #expect(lectures.state.note == nil)
        #expect(lectures.state.detail == nil)
    }

    @Test func aReloadListsTheSessionsAndForksAndKeepsTheNoteShownWhileItReadsAgain() throws {
        let rows = Box([
            try Rows.item(LecturesTests.course, kind: "course", title: "자료구조"),
            try LecturesTests.session(Self.s1, "2주차", date: "2026-03-09"),
            try noted(Self.s1, LecturesTests.n1, text: "노트"),
            try LecturesTests.fork(LecturesTests.n3, from: LecturesTests.n1),
        ])
        let lectures = LectureModel(rows: { rows.value }, files: rig.materials(), run: Self.now)
        lectures.open(session: Self.s1)
        let seen = Box<[LectureModel.Reading?]>([])
        lectures.changed = { state in seen.value.append(state.note) }

        lectures.reload()

        #expect(lectures.state.courses.map(\.title) == ["자료구조"])
        #expect(lectures.state.forks[LecturesTests.n3] == Lectures.ForkOf(session: Self.s1, newer: false))
        #expect(Self.texts(lectures.state.note) == ["노트"])
        #expect(!seen.value.contains(.reading))

        rows.value.append(try noted(Self.s1, LecturesTests.n2, text: "새 노트", at: "2026-03-09T05:00:00.000Z"))
        lectures.reload()

        #expect(Self.texts(lectures.state.note) == ["새 노트"])
        #expect(lectures.state.forks[LecturesTests.n3] == Lectures.ForkOf(session: Self.s1, newer: true))
    }

    // MARK: the transcript of the recording open

    func transcribed(_ segment: String, _ text: String) throws -> CachedRow {
        let body = Data(#"{"blob":"\#(segment)","blocks":[{"block_type":"paragraph","id":"t","refs":[{"blob":"\#(segment)","end_ms":900,"kind":"media_time","start_ms":0,"v":1}],"text":"\#(text)"}],"v":1}"#.utf8)
        let content = FakeHub.digest(body)
        rig.hub.stored[content] = body
        return try Rows.row("artifact", "transcript-\(text)", [
            "id": .string("transcript-\(text)"), "artifact_type": .string("transcript"), "subject_ref": .string("blob:\(segment)"),
            "job_key": .string("transcript:\(segment)"), "pipeline_version": .string("1"), "input_hashes": .array([.string(segment)]),
            "content_blob": .string(content), "created_at": .string("2026-03-09T01:00:00.000Z"),
        ])
    }

    func shelf(_ rows: [CachedRow], run: @escaping (@escaping @Sendable () -> Void) -> Void) -> ShelfModel {
        ShelfModel(
            rows: { rows }, files: rig.materials(), exports: rig.root.appending(path: "exports", directoryHint: .isDirectory), clearCopies: {}, run: run
        )
    }

    @Test func aSegmentsTranscriptIsReadAndOneWithoutIsMissing() throws {
        let segment = Rows.sha("a")
        let shelf = shelf([try transcribed(segment, "들은 말")], run: Self.now)

        shelf.readTranscript(of: segment)
        guard case .read(let transcript) = shelf.state.transcript else {
            Issue.record("no transcript: \(shelf.state.transcript)")
            return
        }
        #expect(transcript.lines.map(\.text) == ["들은 말"])

        shelf.readTranscript(of: Rows.sha("b"))
        #expect(shelf.state.transcript == .missing)
    }

    @Test func theTranscriptOfAnEarlierSegmentThatEndsLastIsDropped() throws {
        let first = Rows.sha("a")
        let second = Rows.sha("b")
        let later = Later()
        let shelf = shelf([try transcribed(first, "앞"), try transcribed(second, "지금")], run: later.run)
        shelf.readTranscript(of: first)
        shelf.readTranscript(of: second)
        try #require(later.count == 2)

        later[1]()
        later[0]()

        guard case .read(let transcript) = shelf.state.transcript else {
            Issue.record("no transcript: \(shelf.state.transcript)")
            return
        }
        #expect(transcript.lines.map(\.text) == ["지금"])
    }

    @Test func theTranscriptOfARecordingClosedBeforeItEndsIsDropped() throws {
        let segment = Rows.sha("a")
        let later = Later()
        let shelf = shelf([try transcribed(segment, "닫음")], run: later.run)
        shelf.readTranscript(of: segment)
        try #require(later.count == 1)

        shelf.dropTranscript()
        later[0]()

        #expect(shelf.state.transcript == .none)
    }
}
