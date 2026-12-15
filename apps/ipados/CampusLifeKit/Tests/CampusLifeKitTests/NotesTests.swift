import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The user's notes (#16 PR8 decision 6): listed newest first, made, and saved only when told, each save one patch of
/// the keys changed from what the editor opened with.
final class NotesTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"

    let store: StoreFixture
    let notes: Notes
    var rev: Int64 = 0

    init() throws {
        let store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        self.store = store
        notes = Notes(data: store.items)
    }

    @Test func theListHoldsNotesOnlyThoseMadeHereFirstThenTheHubsNewestFirst() throws {
        // The cache reads rows by id: the older note's id sorts first, so only the rev order puts the newer first.
        let older = try cached(title: "옛 노트", id: "00000000-0000-4000-8000-000000000000")
        try pull(row(UUID().uuidString.lowercased(), kind: "course", title: "자료구조"))
        let newer = try cached(title: "새 노트", id: "ffffffff-ffff-4fff-bfff-ffffffffffff")
        let made = try notes.create(title: "여기서 쓴 노트", body: "")

        let listed = try notes.list()

        #expect(listed.map(\.id) == [made, newer, older])
        #expect(listed.map(\.pending) == [true, false, false])
        #expect(listed[1].rev == rev)
        #expect(listed[0].rev == nil)
    }

    @Test func aNewNoteSavedTwiceIsMadeOnce() throws {
        let new = NewNote(title: "트리 정리", body: "본문")

        let first = try notes.create(new)
        let second = try notes.create(new)

        #expect(first == second)
        #expect(first == new.id)
        #expect(try sent().count == 1)
        #expect(try notes.list().map(\.id) == [new.id])
    }

    @Test func twoNotesMadeHereShowTheLastMadeFirst() throws {
        let first = try notes.create(title: "먼저", body: "")
        let second = try notes.create(title: "나중", body: "")

        #expect(try notes.list().map(\.id) == [second, first])
    }

    @Test func aNewNoteGoesOutWithLineFeedsAndWithoutAnEmptyBody() throws {
        _ = try notes.create(title: "첫 노트", body: "한 줄\r\n두 줄\r세 줄")
        _ = try notes.create(title: "빈 노트", body: "")

        let creates = try sent().compactMap { mutation -> CreateItem? in
            if case .createItem(let create) = mutation { return create }
            return nil
        }
        #expect(creates.map(\.data.kind) == [.note, .note])
        #expect(creates.map(\.data.body) == ["한 줄\n두 줄\n세 줄", nil])
        #expect(creates.map(\.data.fields) == [[:], [:]])
    }

    @Test func aSaveSendsOnlyTheKeyChangedFromWhatTheEditorOpenedWith() throws {
        let id = try cached(title: "트리", body: "처음 본문", fields: ["refs": .array([])])
        var draft = NoteDraft(try note(id))
        draft.body = "고친 본문"

        try notes.save(draft)

        guard case .patch(let patch)? = try sent().last else {
            Issue.record("no patch went")
            return
        }
        #expect(patch.id == id)
        #expect(patch.set == ["body": SetEntry(seen: .textHash(textHash("처음 본문")), to: .string("고친 본문"))])
    }

    @Test func aSaveCarriesWhatTheEditorOpenedWithSoAnotherDevicesChangeMeetsItAsAConflict() throws {
        let id = try cached(title: "트리", body: "처음 본문")
        var draft = NoteDraft(try note(id))
        try pull(row(id, kind: "note", title: "다른 기기 제목", body: "다른 기기 본문"))
        draft.title = "내 제목"
        draft.body = "내 본문"

        try notes.save(draft)

        guard case .patch(let patch)? = try sent().last else {
            Issue.record("no patch went")
            return
        }
        #expect(patch.set == [
            "title": SetEntry(seen: .value(.string("트리")), to: .string("내 제목")),
            "body": SetEntry(seen: .textHash(textHash("처음 본문")), to: .string("내 본문")),
        ])
    }

    @Test func aBodyAddedToANoteWithoutOneGoesFromNothing() throws {
        let id = try cached(title: "트리")
        var draft = NoteDraft(try note(id))
        draft.body = "새 본문"

        try notes.save(draft)

        guard case .patch(let patch)? = try sent().last else {
            Issue.record("no patch went")
            return
        }
        #expect(patch.set == ["body": SetEntry(seen: .textHash(nil), to: .string("새 본문"))])
    }

    @Test func aDraftLeftAsItWasSendsNothing() throws {
        let id = try cached(title: "트리", body: "한 줄\n두 줄")
        var draft = NoteDraft(try note(id))
        #expect(draft.isChanged == false)
        draft.title = "바꿨다가"
        draft.title = "트리"
        draft.body = "한 줄\r\n두 줄"

        #expect(draft.isChanged == false)
        #expect(draft.changes.isEmpty)
        try notes.save(draft)

        #expect(try sent().isEmpty)
    }

    @Test func aNoteWithoutATitleIsNotSaved() throws {
        let id = try cached(title: "트리", body: "본문")
        var draft = NoteDraft(try note(id))
        draft.title = "   "

        #expect(draft.isChanged)
        #expect(draft.canSave == false)
    }

    @Test func theEvidenceIsReadAndAPlaceThisBuildCannotReadShowsAsUnknown() throws {
        let sha = String(repeating: "ab", count: 32)
        let id = try cached(title: "트리", body: "트리는 비선형이다.[^1]", fields: [
            "refs": .array([
                .object(["key": .string("1"), "locators": .array([
                    .object(["kind": .string("pdf_page"), "blob": .string(sha), "page": .integer(3)]),
                    .object(["kind": .string("hologram"), "blob": .string(sha)]),
                ])]),
                .object(["key": .string("broken")]),
            ]),
        ])

        let refs = try note(id).refs

        #expect(refs.map(\.key) == ["1"])
        let locators = try #require(refs.first).locators
        #expect(locators.first == .pdfPage(blob: sha, page: 3, box: nil))
        #expect(locators.map { $0.text(.korean) } == ["3쪽", "볼 수 없는 종류 (hologram)"])
    }

    @Test func placesReadInTheAndroidAppsWords() throws {
        let sha = String(repeating: "cd", count: 32)
        let words = LocatorWords.korean
        #expect(Locator.pdfPage(blob: sha, page: 2, box: [.integer(0), .integer(0), .integer(1), .integer(1)]).text(words) == "2쪽의 일부")
        #expect(Locator.slide(blob: sha, slide: 4, shape: 2).text(words) == "슬라이드 4, 도형 2")
        #expect(Locator.docPath(blob: sha, headingPath: [], blockIndex: 0).text(words) == "1번째 문단")
        #expect(Locator.lineRange(blob: sha, startLine: 3, endLine: 3).text(words) == "3행")
        #expect(Locator.lineRange(blob: sha, startLine: 3, endLine: 5).text(words) == "3–5행")
        #expect(Locator.imageRegion(blob: sha, box: []).text(words) == "그림의 일부")
        #expect(Locator.document(blob: sha).text(words) == "파일 전체")
    }

    // MARK: helpers

    func note(_ id: String) throws -> Notes.Note {
        try #require(try notes.list().first { $0.id == id })
    }

    func cached(
        title: String, body: String? = nil, fields: [String: JSONValue] = [:], id: String = UUID().uuidString.lowercased()
    ) throws -> String {
        try pull(row(id, kind: "note", title: title, body: body, fields: fields))
        return id
    }

    func row(_ id: String, kind: String, title: String, body: String? = nil, fields: [String: JSONValue] = [:]) -> Change {
        rev += 1
        var data: [String: JSONValue] = [
            "id": .string(id), "kind": .string(kind), "schema_version": .integer(1), "title": .string(title),
            "fields": .object(fields), "rev": .integer(rev),
        ]
        if let body { data["body"] = .string(body) }
        return Change(entity: .item, id: id, rev: rev, deleted: false, data: data)
    }

    func pull(_ changes: Change...) throws {
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(hubID: Self.hub, epoch: Self.epoch, changes: changes, nextSince: rev, hasMore: false))
    }

    func sent() throws -> [Mutation] {
        try store.sync.nextBatch().map { try WireJSON.decode(Mutation.self, from: Data($0.body.utf8)) }
    }
}
