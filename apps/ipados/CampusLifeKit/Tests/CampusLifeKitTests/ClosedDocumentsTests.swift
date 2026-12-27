import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the Hub purged, and what is of a Hub the user moved away from, is closed in every window (#178 decision 10, Android's
/// D43): a purge once the feed was read to its end, and with a word; a move at once, and without one.
struct ClosedDocumentsTests {
    typealias Rows = MaterialShelfTests
    typealias Later = ShelfModelTests.Later
    typealias Step = MaterialsModel.Step

    let rig: MaterialRig
    let store: StoreFixture
    let shelf: ShelfModel
    /// Runs once, after the rows were read and before they are looked at.
    let whileRead = Box<(@Sendable () throws -> Void)?>(nil)
    /// The work of the windows and of reload waits here while isLate.
    let late = Later()
    let isLate = Box(false)
    /// The Attachments of the Hub: two PDFs, and a recording.
    let tree: Change
    let graph: Change
    let sound: Change
    let recording: String

    init() throws {
        rig = try MaterialRig()
        store = try StoreFixture()
        try store.sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        recording = rig.stored("들리는 소리", size: 700)
        tree = try Self.attachment(1, rig.sha, "트리.pdf")
        graph = try Self.attachment(2, rig.stored("그래프", size: 900), "그래프.pdf")
        sound = try Self.attachment(3, recording, nil, role: "audio_segment", "audio/mp4")
        shelf = Self.shelf(of: store, rig, late, isLate, whileRead)
        try pull([tree, graph, sound])
    }

    private static func shelf(
        of store: StoreFixture, _ rig: MaterialRig, _ late: Later, _ isLate: Box<Bool>, _ whileRead: Box<(@Sendable () throws -> Void)?>
    ) -> ShelfModel {
        let sync = Box(store.sync)
        return ShelfModel(
            rows: {
                let rows = try sync.value.shelfRows()
                let hook = whileRead.value
                whileRead.value = nil
                try hook?()
                return rows
            },
            feed: store.sync.feed, files: rig.materials(), exports: rig.root.appending(path: "exports", directoryHint: .isDirectory),
            clearCopies: {}, run: { if isLate.value { late.run($0) } else { $0() } }
        )
    }

    // MARK: the feed

    private static func attachment(_ number: Int, _ blob: String, _ name: String?, role: String = "file", _ mime: String = Material.pdf) throws -> Change {
        let id = "00000000-0000-4000-8000-0000000000\(20 + number)"
        return change("attachment", id, [
            "id": .string(id), "capture_id": .string(ViewerWindowTests.capture), "blob_sha256": .string(blob), "role": .string(role),
            "original_filename": name.map(JSONValue.string) ?? .null, "detected_mime": .string(mime), "cloud_policy": .string("local_only"),
        ])
    }

    /// The PDF content made of blob, at the second at.
    private static func rendition(_ content: String, of blob: String, at second: Int) -> Change {
        change("artifact", "rendition-\(content.prefix(8))", [
            "id": .string("rendition-\(content.prefix(8))"), "artifact_type": .string("rendition"), "subject_ref": .string("blob:\(blob)"),
            "job_key": .string("rendition:\(content)"), "pipeline_version": .string("1"), "input_hashes": .array([.string(blob)]),
            "content_blob": .string(content), "created_at": .string("2026-03-09T01:00:0\(second).000Z"),
        ])
    }

    private static func change(_ entity: String, _ id: String, _ data: [String: JSONValue]) -> Change {
        Change(entity: EntityName(rawValue: entity), id: id, rev: 1, deleted: false, data: data)
    }

    private static func change(_ row: CachedRow) throws -> Change {
        change(row.entity, row.id, try WireJSON.decode([String: JSONValue].self, from: Data(row.data.utf8)))
    }

    private func gone(_ change: Change) -> Change {
        Change(entity: change.entity, id: change.id, rev: 2, deleted: true, data: nil)
    }

    /// A page of the feed, the last of its pull unless hasMore; the screens read the store again after each, as after a pass.
    private func page(_ changes: [Change], hasMore: Bool = false, to shelf: ShelfModel? = nil) throws {
        let since = try #require(try store.sync.standing()).cursor
        try store.sync.applyPage(ChangesPage(
            hubID: StoreFixture.hubID, epoch: StoreFixture.epoch, changes: changes, nextSince: since + 1, hasMore: hasMore
        ))
        (shelf ?? self.shelf).reload()
    }

    private func pull(_ changes: [Change], hasMore: Bool = false) throws {
        try store.sync.beginPull()
        try page(changes, hasMore: hasMore)
    }

    /// A purge that is in the store, while the lists are drawn as they were.
    private func purgeUnseen(_ change: Change) throws {
        try store.sync.beginPull()
        let since = try #require(try store.sync.standing()).cursor
        try store.sync.applyPage(ChangesPage(
            hubID: StoreFixture.hubID, epoch: StoreFixture.epoch, changes: [gone(change)], nextSince: since + 1, hasMore: false
        ))
    }

    // MARK: the windows

    private func entry(_ change: Change) throws -> MaterialShelf.Entry {
        try #require(shelf.state.shelf.unfiled.first { $0.id == change.id })
    }

    private func runLate() {
        isLate.value = false
        for index in 0..<late.count { late[index]() }
    }

    private func isShown(_ window: ViewerWindow) -> Bool {
        if case .showing? = window.state.open?.step { true } else { false }
    }

    // MARK: a purge

    @Test func aDocumentPurgedAtTheHubIsClosedInEveryWindowThatHasItAndSaysSo() throws {
        let (one, two, three) = (shelf.window(), shelf.window(), shelf.window())
        one.view(try entry(tree))
        two.open(.page(blob: rig.sha, page: 3), name: "트리.pdf")
        three.view(try entry(graph))
        #expect([one, two, three].allSatisfy(isShown))

        try pull([gone(tree)])

        for window in [one, two] {
            #expect(window.state.open?.step == .purged)
            #expect(window.state.open?.subject.name == "트리.pdf", "the user is told which it was")
            #expect(window.state.open?.paper == nil, "nothing is written on it any more")
            #expect(window.state.text == .none)
        }
        #expect(isShown(three))
        one.close(.view)
        #expect(one.state == ViewerWindow.State())
        #expect(two.state.open?.step == .purged)
    }

    /// As Android closes a recording whose Attachment is purged.
    @Test func aRecordingPurgedIsClosedToo() throws {
        let window = shelf.window()
        window.open(.media(blob: recording, offsetMs: 400), name: "녹음 1", mediaType: "audio/mp4")
        try pull([gone(tree)])
        #expect(isShown(window))

        try pull([gone(sound)])

        #expect(window.state.open?.step == .purged && window.state.transcript == .none)
    }

    /// The cache is emptied as the epoch changes, and filled page by page: what is missing may come with the next.
    @Test func nothingIsClosedWhileTheFeedIsReadAnew() throws {
        let window = shelf.window()
        window.view(try entry(tree))
        let open = window.state

        try store.sync.epochChanged(StoreFixture.epoch2)
        shelf.reload()
        #expect(window.state == open)
        try pull([graph], hasMore: true)
        #expect(window.state == open)
        // The pull stopped there, and the next goes on.
        try pull([sound], hasMore: true)
        #expect(window.state == open)

        try page([tree])
        #expect(window.state == open)
    }

    @Test func whatTheFeedReadAnewDoesNotHaveAtItsEndIsClosed() throws {
        let window = shelf.window()
        window.view(try entry(tree))
        try store.sync.epochChanged(StoreFixture.epoch2)
        try pull([graph], hasMore: true)
        #expect(isShown(window))

        try page([sound])

        #expect(window.state.open?.step == .purged)
    }

    /// The window made again shows what it had while the cache is half filled, and no pull has ended in this process.
    @Test func nothingIsClosedInANewProcessUntilAPullOfItsOwnEnds() throws {
        try store.sync.epochChanged(StoreFixture.epoch2)
        try pull([graph], hasMore: true)
        try store.reopen()
        let shelf = Self.shelf(of: store, rig, late, isLate, whileRead)
        let window = shelf.window()
        window.open(.page(blob: rig.sha, page: 0), name: "트리.pdf")

        shelf.reload()
        #expect(isShown(window))
        try store.sync.beginPull()
        try page([sound], hasMore: true, to: shelf)
        #expect(isShown(window))
        try page([tree], to: shelf)
        #expect(isShown(window))

        try store.sync.beginPull()
        try page([gone(tree)], to: shelf)
        #expect(window.state.open?.step == .purged)
    }

    @Test func aCacheThatDoesNotReadClosesNothing() throws {
        let window = shelf.window()
        window.view(try entry(tree))
        whileRead.value = { throw StoreError.gone("no store") }
        shelf.reload()
        #expect(isShown(window))
    }

    /// The rows were read before the document came with the next pull and was opened: they say nothing of it.
    @Test func whatWasOpenedSinceTheRowsWereReadIsNotJudgedByThem() throws {
        let new = try Self.attachment(4, rig.stored("새 자료", size: 300), "새 자료.pdf")
        let window = shelf.window()
        let (sync, blob) = (Box(store.sync), rig.stored("새 자료", size: 300))
        whileRead.value = {
            try sync.value.applyPage(ChangesPage(
                hubID: StoreFixture.hubID, epoch: StoreFixture.epoch, changes: [new], nextSince: 9, hasMore: false
            ))
            window.open(.page(blob: blob, page: 0), name: "새 자료.pdf")
        }

        shelf.reload()

        #expect(isShown(window))
    }

    /// The window had what was purged open as the rows were read, and the user opened another before they were looked at.
    @Test func whatTookThePlaceOfWhatWasPurgedStaysOpen() throws {
        let window = shelf.window()
        window.view(try entry(tree))
        try purgeUnseen(tree)
        let other = try entry(graph)
        whileRead.value = { window.view(other) }

        shelf.reload()

        #expect(isShown(window) && window.state.open?.subject.name == "그래프.pdf")
    }

    // MARK: which Blob

    @Test(arguments: [false, true]) func aCitedEditionIsJudgedByItsOwnBlobAndNotByTheNewest(isOldPurged: Bool) throws {
        let word = rig.stored("원본 문서", size: 500)
        let (before, after) = (rig.stored("앞 판", size: 400), rig.stored("새 판", size: 450))
        let file = try Self.attachment(4, word, "보고서.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        let (old, new) = (Self.rendition(before, of: word, at: 1), Self.rendition(after, of: word, at: 2))
        try pull([file, old, new])
        let (cited, viewed) = (shelf.window(), shelf.window())
        cited.open(.page(blob: before, page: 2), name: "보고서.docx")
        viewed.view(try entry(file))
        #expect(viewed.state.open?.subject.viewedBlob == after)

        try pull([gone(isOldPurged ? old : new)])

        #expect(isShown(cited) == !isOldPurged)
        #expect(isShown(viewed) == isOldPurged)
        #expect((isOldPurged ? cited : viewed).state.open?.step == .purged)
    }

    /// The same bytes came with two Captures, and the user purged one: that file is gone, and a citation of the bytes opens.
    @Test func aFilePurgedIsClosedThoughAnotherHasTheSameBytes() throws {
        try pull([try Self.attachment(4, rig.sha, "트리 복사본.pdf")])
        let (viewed, cited) = (shelf.window(), shelf.window())
        viewed.view(try entry(tree))
        cited.open(.page(blob: rig.sha, page: 0), name: "트리.pdf")

        try pull([gone(tree)])

        #expect(viewed.state.open?.step == .purged)
        #expect(isShown(cited))
    }

    /// A row of a later Hub may name the Blob where this build does not look.
    @Test func aRowThatDoesNotReadHasTheBlobItNames() throws {
        let window = shelf.window()
        window.open(.page(blob: rig.sha, page: 0), name: "트리.pdf")
        let later = Self.change("attachment", "later", ["id": .string("later"), "blobs": .array([.string(rig.sha)])])
        try pull([gone(tree), later])
        #expect(isShown(window))
        try pull([gone(later)])
        #expect(window.state.open?.step == .purged)
    }

    /// As of a damaged cache.
    @Test func anArtifactThatDoesNotReadHasTheBlobItNames() throws {
        let window = shelf.window()
        window.open(.page(blob: rig.sha, page: 0), name: "트리.pdf")
        let session = try #require(window.sessions.first)
        func holds(_ data: String) -> Bool { MaterialShelf.holds(session, in: [CachedRow(entity: "artifact", id: "a", rev: 1, data: data)]) }
        #expect(holds("[\(rig.sha)") && !holds("[another"))
    }

    /// A note may cite it, handwriting not sent yet is on it, a file is named after it, an extraction is of it: none is it.
    @Test(arguments: ["a note", "handwriting", "a file's name", "an artifact"])
    func whatOnlyNamesTheBlobDoesNotHoldTheDocument(_ what: String) throws {
        switch what {
        case "a note":
            let cites = JSONValue.object(["v": .integer(1), "kind": .string("pdf_page"), "blob": .string(rig.sha), "page": .integer(1)])
            let ref = JSONValue.object(["key": .string("1"), "locators": .array([cites])])
            try pull([Self.change(try Rows.item("note", kind: "note", title: "노트", fields: ["refs": .array([ref])]))])
        case "handwriting":
            let stroke = Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: 0.1, y: 0.1)])
            let strokes = Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: [stroke])
            _ = try store.ink.save(strokes, drawing: Data("d".utf8), on: InkPage(target: rig.sha, number: 1), from: nil)
        case "a file's name":
            try pull([try Self.attachment(4, rig.stored("다른 자료", size: 300), "\(rig.sha).pdf")])
        default:
            try pull([Self.rendition(rig.stored("본문", size: 300), of: rig.sha, at: 1)])
        }
        #expect(try store.sync.shelfRows().count { $0.data.contains(rig.sha) } == 2, "no other row names it")
        let window = shelf.window()
        window.open(.page(blob: rig.sha, page: 0), name: "트리.pdf")
        #expect(isShown(window))

        try pull([gone(tree)])

        #expect(window.state.open?.step == .purged)
    }

    // MARK: what is under way

    @Test func aLoadThatEndsAfterThePurgeOpensNothing() throws {
        let window = shelf.window()
        let entry = try entry(tree)
        isLate.value = true
        window.view(entry)
        window.export(entry)
        isLate.value = false
        try pull([gone(tree)])
        #expect(window.state.open?.step == .purged && window.state.saving?.step == .purged)

        runLate()

        #expect(window.state.open?.step == .purged && window.state.saving?.step == .purged)
        #expect(window.state.text == .none)
        window.retry(.view)
        #expect(window.state.open?.step == .purged, "a press that came too late opened it again")
    }

    /// The system's sheet has the file, and the user is choosing where it goes.
    @Test func aSaveSheetThatIsOpenKeepsWhatItSaves() throws {
        let window = shelf.window()
        window.export(try entry(tree))
        let saving = try #require(window.state.saving)
        guard case .choosing(let file) = saving.step else {
            Issue.record("no sheet: \(saving.step)")
            return
        }
        let copy = window.exportCopy(of: file, name: "트리.pdf")

        try pull([gone(tree)])
        #expect(window.state.saving == saving)
        try store.sync.changeHub()
        #expect(window.state.saving == saving)
        #expect(try Data(contentsOf: copy) == rig.slides)

        window.exported(copy)
        window.close(.export)
        #expect(window.state == ViewerWindow.State())
    }

    /// As from a note that cites what was purged, while a copy is here still.
    @Test func whatWasPurgedBeforeItWasOpenedIsClosedAsItOpens() throws {
        try pull([gone(tree)])
        let window = shelf.window()
        window.open(.page(blob: rig.sha, page: 0), name: "트리.pdf")
        #expect(window.state.open?.step == .purged)
    }

    /// The list was drawn before the purge, and the pass that brought it has not had it drawn again.
    @Test func whatAListStillOffersAfterThePurgeIsClosedAsItOpens() throws {
        let window = shelf.window()
        let entry = try entry(tree)
        try purgeUnseen(tree)
        window.view(entry)
        #expect(window.state.open?.step == .purged)
    }

    @Test func aSaveOfWhatAListStillOffersAfterThePurgeSaysSo() throws {
        let window = shelf.window()
        let entry = try entry(tree)
        try purgeUnseen(tree)
        rig.paired.value = false
        window.export(entry)
        #expect(window.state.saving?.step == .purged)
    }

    @Test func theTextOfWhatIsOpenStaysAsAnotherFileIsPurgedOnItsWayElsewhere() throws {
        let window = shelf.window()
        window.view(try entry(graph))
        #expect(window.state.text == .missing)
        rig.paired.value = false
        window.export(try entry(tree))

        try pull([gone(tree)])

        #expect(window.state.saving?.step == .purged)
        #expect(isShown(window) && window.state.text == .missing)
    }

    // MARK: another Hub

    @Test func aMoveToAnotherHubClosesEveryWindowAtOnceAndWithoutAWord() throws {
        let windows = (0..<4).map { _ in shelf.window() }
        windows[0].view(try entry(tree))
        windows[1].open(.media(blob: recording, offsetMs: 0), name: "녹음 1", mediaType: "audio/mp4")
        windows[2].miss("이 근거를 이 iPad에서 열지 못함")
        try pull([gone(graph)])
        windows[3].open(.page(blob: try #require(graph.data?["blob_sha256"].flatMap { if case .string(let blob) = $0 { blob } else { nil } }), page: 0), name: "그래프.pdf")
        #expect(windows[3].state.open?.step == .purged)

        try store.sync.changeHub()

        #expect(windows.allSatisfy { $0.state == ViewerWindow.State() })
        #expect(shelf.state.shelf == .empty, "what the Hub before had is offered still")
        try store.sync.knowHub(hubID: StoreFixture.otherHubID, epoch: StoreFixture.epoch2)
        try pull([])
        #expect(windows.allSatisfy { $0.state == ViewerWindow.State() })
    }

    @Test func aLoadOfTheHubBeforeOpensNothingAfterTheMove() throws {
        let window = shelf.window()
        let entry = try entry(tree)
        isLate.value = true
        window.view(entry)
        window.export(entry)
        shelf.reload()

        try store.sync.changeHub()
        runLate()

        #expect(window.state == ViewerWindow.State())
        #expect(shelf.state.shelf == .empty)
    }

    /// "강의" of the store's session, which has the tree among its files, told of a move as the app tells it.
    private func lectures() throws -> LectureModel {
        let session = LecturesTests.s1
        try pull([
            try Self.change(LecturesTests.session(session, "2주차", date: "2026-03-09")),
            try Self.change(Rows.relation("attachment:\(tree.id)", "item:\(session)")),
            try Self.change(LecturesTests.note(LecturesTests.n1, of: session, content: "c", at: "2026-03-09T01:00:00.000Z")),
            try Self.change(LecturesTests.fork("fork", from: LecturesTests.n1)),
        ])
        let (sync, whileRead) = (Box(store.sync), whileRead)
        let lectures = LectureModel(
            rows: {
                let rows = try sync.value.shelfRows()
                let hook = whileRead.value
                whileRead.value = nil
                try hook?()
                return rows
            },
            files: rig.materials(), run: { $0() }
        )
        store.sync.feed.followMoves { [weak lectures] in lectures?.hubMoved() }
        return lectures
    }

    /// Not only once the first pass at the new Hub has ended, which reads every screen again.
    @Test func theLecturesOfTheHubBeforeAreOfferedNoMoreAfterTheMove() throws {
        let lectures = try lectures()
        lectures.reload()
        lectures.open(session: LecturesTests.s1)
        #expect(lectures.state.detail?.materials.map(\.id) == [tree.id])
        #expect(!lectures.state.courses.isEmpty && !lectures.state.forks.isEmpty)

        try store.sync.changeHub()

        #expect(lectures.state.detail == nil && lectures.state.note == .gone)
        #expect(lectures.state.courses.isEmpty && lectures.state.forks.isEmpty)
        #expect(shelf.state.shelf == .empty, "the shelf is not told")
    }

    @Test func lecturesReadBeforeTheMoveAreNotShownAfterIt() throws {
        let lectures = try lectures()
        let sync = Box(store.sync)
        whileRead.value = { try sync.value.changeHub() }
        lectures.reload()
        #expect(lectures.state == LectureModel.State())
    }

    @Test func aLectureReadBeforeTheMoveIsNotShownAfterIt() throws {
        let lectures = try lectures()
        let sync = Box(store.sync)
        whileRead.value = { try sync.value.changeHub() }
        lectures.open(session: LecturesTests.s1)
        #expect(lectures.state.detail == nil && lectures.state.note == .gone)
    }

    @Test func aShelfReadBeforeTheMoveIsNotShownAfterIt() throws {
        let sync = Box(store.sync)
        whileRead.value = { try sync.value.changeHub() }
        shelf.reload()
        #expect(shelf.state.shelf == .empty)
    }
}
