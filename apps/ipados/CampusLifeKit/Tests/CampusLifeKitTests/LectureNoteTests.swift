import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// An AI note as "강의 상세" shows it, by the Hub's display rules (lecture_admin, #16 PR8d decision 3); the Hub's note
/// jobs read only from processing_summary (decision 9); a segment's transcript and the line heard at a time (decision 7).
struct LectureNoteTests {
    static let fixtures = URL(filePath: "../../../../../packages/api-contracts/fixtures/", directoryHint: .isDirectory, relativeTo: URL(filePath: #filePath))

    static func block(_ type: String, _ text: String? = "글", payload: [String: JSONValue]? = nil, refs: [Locator] = []) -> ArtifactBody.Block {
        ArtifactBody.Block(id: "b", type: type, text: text, payload: payload, refs: refs)
    }

    static func shown(_ blocks: [ArtifactBody.Block], warnings: [ArtifactBody.Warning] = []) -> NoteShown {
        NoteShown(ArtifactBody(blocks: blocks, warnings: warnings), artifactID: "a", createdAt: nil, previous: false)
    }

    static func quiz(_ payload: [String: JSONValue]?) -> NoteShown.Shape? {
        shown([block("quiz", "문제", payload: payload)]).blocks.first?.shape
    }

    // MARK: blocks

    @Test func theSessionNoteFixtureShowsAsTheHubShowsIt() throws {
        let data = try Data(contentsOf: Self.fixtures.appending(path: "valid/artifact/lecture_note/session_note.json"))
        let note = NoteShown(try ArtifactBody.read(data), artifactID: "a", createdAt: nil, previous: false)

        #expect(note.blocks.map(\.shape) == [
            .heading("연결 리스트: 삽입과 삭제"),
            .paragraph("앞 노드를 알면 삽입은 O(1)입니다: prev.next = new, new.next = old."),
            .paragraph("칠판의 그림은 다음 시간에 다시 설명한다고 했습니다."),
            .question("이중 연결 리스트에서 삭제는 무엇이 달라질까요?"),
            .quiz(question: "단일 연결 리스트에서 앞 노드를 알 때 삽입의 시간 복잡도는?", choices: ["O(1)", "O(log n)", "O(n)"], answer: 0, explanation: "앞 노드의 next만 바꿉니다."),
        ])
        #expect(note.blocks.map(\.refs.count) == [1, 2, 0, 1, 1])
        #expect(note.warnings == ["2개 제외: 클라우드 정책상 노트를 만드는 곳에 보낼 수 없는 녹음·사진 2개가 이 노트에 들어가지 않았습니다."])
    }

    @Test func aQuizShowsItsAnswerOnlyWhenItIsOneOfItsChoices() {
        let choices: JSONValue = .array([.string("가"), .string("나")])

        #expect(Self.quiz(["choices": choices, "answer": .integer(1)]) == .quiz(question: "문제", choices: ["가", "나"], answer: 1, explanation: nil))
        #expect(Self.quiz(["choices": choices, "answer": .integer(2)]) == .quiz(question: "문제", choices: ["가", "나"], answer: nil, explanation: nil))
        #expect(Self.quiz(["choices": choices, "answer": .integer(-1)]) == .quiz(question: "문제", choices: ["가", "나"], answer: nil, explanation: nil))
        #expect(Self.quiz(["choices": choices, "answer": .string("0")]) == .quiz(question: "문제", choices: ["가", "나"], answer: nil, explanation: nil))
        #expect(Self.quiz(["choices": choices, "answer": .bool(true)]) == .quiz(question: "문제", choices: ["가", "나"], answer: nil, explanation: nil))
    }

    @Test func aQuizWithoutAPayloadIsItsQuestionAlone() {
        #expect(Self.quiz(nil) == .quiz(question: "문제", choices: [], answer: nil, explanation: nil))
        #expect(Self.quiz(["answer": .integer(0)]) == .quiz(question: "문제", choices: [], answer: nil, explanation: nil))
    }

    @Test func aQuizKeepsItsStringChoicesAndAStringExplanation() {
        let payload: [String: JSONValue] = [
            "choices": .array([.string("가"), .integer(3), .string("나")]), "answer": .integer(1), "explanation": .string("설명"),
        ]
        #expect(Self.quiz(payload) == .quiz(question: "문제", choices: ["가", "나"], answer: 1, explanation: "설명"))
        #expect(Self.quiz(["explanation": .integer(1)]) == .quiz(question: "문제", choices: [], answer: nil, explanation: nil))
    }

    @Test func aBlockTypeThisBuildDoesNotShowIsItsNameAndText() {
        let note = Self.shown([Self.block("formula", "E = mc^2"), Self.block("table", nil)])

        #expect(note.blocks.map(\.shape) == [.other(type: "formula", text: "E = mc^2"), .other(type: "table", text: "")])
    }

    @Test func theModelsTextIsKeptAsItWasWritten() {
        let text = "**굵게** [링크](https://example.invalid) <b>태그</b>\n둘째 줄"
        #expect(Self.shown([Self.block("paragraph", text)]).blocks.first?.shape == .paragraph(text))
    }

    // MARK: warnings

    @Test func theFourWarningsAreSentencesOfTheirCount() {
        let words = [
            ArtifactBody.Warning(code: "inputs_excluded", count: 3), .init(code: "inputs_unprocessed", count: 1),
            .init(code: "citations_refused", count: 2), .init(code: "blocks_refused", count: 4),
        ].map(NoteWords.warning)

        #expect(words == [
            "3개 제외: 클라우드 정책상 노트를 만드는 곳에 보낼 수 없는 녹음·사진 3개가 이 노트에 들어가지 않았습니다.",
            "Hub가 읽지 못한 입력 1개가 이 노트에 들어가지 않았습니다.",
            "Hub가 확인하지 못한 인용 2개를 뺐습니다.",
            "Hub가 읽지 못한 블록 4개를 뺐습니다.",
        ])
    }

    /// #179 decision 10: what did not fit in the note's prompt, and what the model did not read to its end (#228).
    @Test func aWarningOfWhatWasLeftOutOrCutIsASentenceOfItsCount() {
        #expect(NoteWords.warning(.init(code: "inputs_truncated", count: 5)) == "노트 하나에 담을 수 있는 양을 넘은 블록 5개가 이 노트에 들어가지 않았습니다.")
        #expect(NoteWords.warning(.init(code: "inputs_cut", count: 2)) == "잘린 입력 2개: 모델이 사진·쪽 2개를 끝까지 읽지 못해 그 뒤의 글이 이 노트에 들어가지 않았습니다.")
    }

    @Test func aWarningThisBuildCannotSayIsItsCode() {
        #expect(NoteWords.warning(.init(code: "something_new", count: 1)) == "이 기기가 말로 옮기지 못하는 경고가 있습니다: something_new")
        #expect(NoteWords.warning(.init(code: "inputs_excluded", count: nil)) == "이 기기가 말로 옮기지 못하는 경고가 있습니다: inputs_excluded")
    }

    // MARK: the Hub's jobs (decision 9)

    static func summary(_ counts: [String: Int64], reasons: [String: Int64] = [:]) -> [String: JSONValue] {
        var summary: [String: JSONValue] = [:]
        for state in ["pending", "running", "retry_wait", "succeeded", "failed", "blocked", "cancelled"] {
            summary[state] = .integer(counts[state] ?? 0)
        }
        summary["blocked_reasons"] = .object(reasons.mapValues(JSONValue.integer))
        return summary
    }

    @Test(arguments: ["pending", "running", "retry_wait"])
    func aJobUnderWayIsMakingWithANoteOrWithout(_ state: String) {
        let summary = Self.summary([state: 1, "blocked": 2, "failed": 1], reasons: ["policy_blocked": 2])

        #expect(NoteStatus.of(summary, hasNote: true) == .making)
        #expect(NoteStatus.of(summary, hasNote: false) == .making)
    }

    @Test func withANoteShownABlockedOrFailedJobIsNotSaid() {
        let summary = Self.summary(["blocked": 1, "failed": 1, "succeeded": 1], reasons: ["budget_blocked": 1])

        #expect(NoteStatus.of(summary, hasNote: true) == NoteStatus.none)
    }

    @Test func withoutANoteBlockedComesBeforeFailedWithItsReasons() {
        let blocked = Self.summary(["blocked": 3, "failed": 1], reasons: ["policy_blocked": 1, "needs_conversion": 2])
        #expect(NoteStatus.of(blocked, hasNote: false) == .blocked(["needs_conversion", "policy_blocked"]))
        #expect(NoteStatus.of(Self.summary(["failed": 1]), hasNote: false) == .failed)
        #expect(NoteStatus.of(Self.summary(["succeeded": 1, "cancelled": 1]), hasNote: false) == NoteStatus.none)
        #expect(NoteStatus.of(nil, hasNote: false) == NoteStatus.none)
    }

    @Test func eachStatusWithoutANoteSaysWhereTheHubIs() {
        #expect(NoteWords.missing(.making) == "Hub가 노트를 만드는 중입니다.")
        #expect(NoteWords.missing(.blocked(["needs_conversion", "mystery"])) == "Hub가 노트를 만들지 못하고 멈췄습니다: 녹음을 바꿀 도구가 Hub에 없습니다, mystery")
        #expect(NoteWords.missing(.failed) == "Hub에서 노트를 만들지 못했습니다.")
        #expect(NoteWords.missing(.none) == "이 강의의 AI 노트가 아직 없습니다.")
    }

    @Test func theFiveBlockedReasonsAreSaidInKorean() {
        let codes = ["needs_conversion", "policy_blocked", "budget_blocked", "confirmation_required", "not_set_up"]
        #expect(codes.map(NoteWords.blocked) == [
            "녹음을 바꿀 도구가 Hub에 없습니다",
            "입력의 클라우드 정책이 보내기를 막습니다",
            "비용이 예산을 넘습니다",
            "보내기 전에 확인을 기다립니다",
            "노트를 만들 곳이 Hub에 설정되지 않았습니다",
        ])
        #expect(NoteWords.blocked("unsupported") == "unsupported")
    }

    // MARK: a segment's transcript (decision 7)

    static let segment = String(repeating: "a", count: 64)

    @Test func aTranscriptLineSpansItsSegmentsRefsOnly() {
        let other = String(repeating: "b", count: 64)
        let body = ArtifactBody(blocks: [
            Self.block("paragraph", "하나", refs: [.mediaTime(anchor: .blob(Self.segment), startMs: 0, endMs: 1500)]),
            Self.block("paragraph", "둘", refs: [
                .mediaTime(anchor: .blob(other), startMs: 0, endMs: 9), .mediaTime(anchor: .capture("c"), startMs: 0, endMs: 9),
                .mediaTime(anchor: .blob(Self.segment), startMs: 1500, endMs: 2000), .mediaTime(anchor: .blob(Self.segment), startMs: 2500, endMs: 3000),
            ]),
            Self.block("paragraph", "셋"),
        ], warnings: [])

        let transcript = Transcript(body, segment: Self.segment)

        #expect(transcript.lines.map(\.text) == ["하나", "둘", "셋"])
        #expect(transcript.lines.map(\.spans) == [[0...1500], [1500...2000, 2500...3000], []])
        #expect(transcript.lines.map(\.startMs) == [0, 1500, nil])
    }

    @Test func theLineHeardAtATimeIsTheOneWhoseSpanHoldsItItsEndNotCounted() {
        let body = ArtifactBody(blocks: [
            ArtifactBody.Block(id: "1", type: "paragraph", text: "하나", payload: nil, refs: [.mediaTime(anchor: .blob(Self.segment), startMs: 0, endMs: 1500)]),
            ArtifactBody.Block(id: "2", type: "paragraph", text: "둘", payload: nil, refs: [.mediaTime(anchor: .blob(Self.segment), startMs: 1500, endMs: 2000)]),
            ArtifactBody.Block(id: "3", type: "paragraph", text: "셋", payload: nil, refs: [.mediaTime(anchor: .blob(Self.segment), startMs: 2500, endMs: 2500)]),
        ], warnings: [])
        let transcript = Transcript(body, segment: Self.segment)

        #expect(transcript.line(at: 0) == "1")
        #expect(transcript.line(at: 1499) == "1")
        #expect(transcript.line(at: 1500) == "2")
        #expect(transcript.line(at: 2000) == nil)
        #expect(transcript.line(at: 2500) == "3")
        #expect(transcript.line(at: 9000) == nil)
    }

    @Test func theTranscriptFixtureListsItsThreeParagraphs() throws {
        let data = try Data(contentsOf: Self.fixtures.appending(path: "valid/artifact/transcript/three_paragraphs.json"))
        let transcript = Transcript(try ArtifactBody.read(data), segment: "1b0df538e72bcb5f9e75a2860fa21a53a39307e35f01dacd5781e63f99f17dc1")

        #expect(transcript.lines.map(\.startMs) == [0, 6200, 14800])
        #expect(transcript.line(at: 15_000) == transcript.lines.last?.id)
        #expect(transcript.line(at: 15_000) != nil)
    }
}
