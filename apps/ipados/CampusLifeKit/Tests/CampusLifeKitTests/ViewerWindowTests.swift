import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What one window has open of "Hub의 자료" (#178 decisions 5 and 6): its own, whatever another window opens, closes or saves;
/// the text and the transcript of what is open; and where a citation opens.
struct ViewerWindowTests {
    typealias Rows = MaterialShelfTests
    typealias Later = ShelfModelTests.Later
    typealias Session = MaterialsModel.Session

    let rig: MaterialRig
    let exports: URL
    /// Another PDF the Hub holds, beside the one of rig.
    let other: String

    init() throws {
        rig = try MaterialRig()
        exports = rig.root.appending(path: "exports", directoryHint: .isDirectory)
        other = rig.stored("그래프", size: 900)
    }

    static func now(_ run: @escaping @Sendable () -> Void) { run() }

    // MARK: what the cache holds

    static let capture = "00000000-0000-4000-8000-000000000011"

    static func attachment(_ number: Int, _ blob: String, _ name: String, _ mime: String = Material.pdf) throws -> CachedRow {
        let id = "00000000-0000-4000-8000-0000000000\(20 + number)"
        return try Rows.row("attachment", id, [
            "id": .string(id), "capture_id": .string(capture), "blob_sha256": .string(blob), "role": .string("file"),
            "original_filename": .string(name), "detected_mime": .string(mime), "cloud_policy": .string("local_only"),
        ])
    }

    func artifact(_ type: String, of blob: String, _ body: Data) throws -> CachedRow {
        let content = FakeHub.digest(body)
        rig.hub.stored[content] = body
        return try Rows.row("artifact", "\(type)-\(content)", [
            "id": .string("\(type)-\(content)"), "artifact_type": .string(type), "subject_ref": .string("blob:\(blob)"),
            "job_key": .string("\(type):\(blob)"), "pipeline_version": .string("1"), "input_hashes": .array([.string(blob)]),
            "content_blob": .string(content), "created_at": .string("2026-03-09T01:00:00.000Z"),
        ])
    }

    /// The extraction of blob, whose last slide is slide.
    func extraction(of blob: String, _ text: String, slide: Int) throws -> CachedRow {
        try artifact("extraction", of: blob, ExtractionTextTests.body([ExtractionTextTests.block(0, text, slide: slide)]))
    }

    func transcript(of segment: String, _ text: String) throws -> CachedRow {
        try artifact("transcript", of: segment, Data(#"{"blob":"\#(segment)","blocks":[{"block_type":"paragraph","id":"t","refs":[{"blob":"\#(segment)","end_ms":900,"kind":"media_time","start_ms":0,"v":1}],"text":"\#(text)"}],"v":1}"#.utf8))
    }

    /// The device's shelf of rows, read; its windows open on run.
    func shelf(_ more: [CachedRow] = [], run: @escaping (@escaping @Sendable () -> Void) -> Void = now) throws -> ShelfModel {
        let rows = try [Self.attachment(1, rig.sha, "트리.pdf"), Self.attachment(2, other, "그래프.pdf")] + more
        let started = Box(false)
        let shelf = ShelfModel(rows: { rows }, feed: Feed(), files: rig.materials(), exports: exports, clearCopies: {}, run: { work in
            if started.value { run(work) } else { work() }
        })
        shelf.reload()
        started.value = true
        return shelf
    }

    func entry(_ name: String, in shelf: ShelfModel) throws -> MaterialShelf.Entry {
        try #require(shelf.state.shelf.unfiled.first { $0.attachment.originalFilename == name })
    }

    static func texts(_ window: ViewerWindow) -> [String]? {
        guard case .read(let text) = window.state.text else { return nil }
        return text.blocks.map(\.text)
    }

    static func lines(_ window: ViewerWindow) -> [String]? {
        guard case .read(let transcript) = window.state.transcript else { return nil }
        return transcript.lines.map(\.text)
    }

    // MARK: the document and the screen

    @Test func goingToTheScreenLeavesTheDocumentOpenAtItsPageAndTheWayBackIsToIt() throws {
        let shelf = try shelf([extraction(of: rig.sha, "트리의 뿌리", slide: 1)])
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        window.turned(page: 2)
        #expect(window.state.stand == .beside)
        let open = window.state.open

        window.showScreen()

        #expect(window.state.stand == .behind)
        #expect(window.state.open == open && open?.page == 2)
        #expect(Self.texts(window) == ["트리의 뿌리"])

        window.showDocument()
        #expect(window.state.stand == .beside && window.state.open == open)
    }

    @Test func aloneTheDocumentStaysAloneUntilTheUserWantsTheScreenOrBoth() throws {
        let shelf = try shelf()
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        window.showAlone(true)
        #expect(window.state.stand == .alone)
        window.showDocument()
        window.turned(page: 1)
        #expect(window.state.stand == .alone)
        window.showAlone(false)
        #expect(window.state.stand == .beside)

        window.showAlone(true)
        window.showScreen()
        #expect(window.state.stand == .behind)
    }

    @Test func whatIsDoneWithTheDocumentDoesNotMoveThePanes() throws {
        let shelf = try shelf()
        let window = shelf.window()
        window.showScreen()
        window.showAlone(true)
        #expect(window.state == ViewerWindow.State(), "there is nothing to move")

        let entry = try entry("트리.pdf", in: shelf)
        window.view(entry)
        window.showAlone(true)
        window.show(text: true)
        window.show(text: false)
        window.retry(.view)
        #expect(window.state.stand == .alone)
        window.showScreen()
        window.export(entry)
        window.close(.export)
        #expect(window.state.stand == .behind)
    }

    /// Whatever opens comes to the user: from the shelf or as evidence, though the one before was behind.
    @Test func whatOpensComesBeforeTheScreen() throws {
        let shelf = try shelf()
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        window.showScreen()
        window.open(.page(blob: other, page: 1), name: "그래프.pdf")
        #expect(window.state.stand == .beside)
        window.showScreen()
        window.view(try entry("트리.pdf", in: shelf))
        #expect(window.state.stand == .beside)

        window.showScreen()
        window.close(.view)
        #expect(window.state == ViewerWindow.State())
    }

    @Test func withoutADocumentNothingStandsBesideTheScreen() throws {
        let window = try shelf().window()
        window.showScreen()
        window.showAlone(true)
        window.showDocument()
        #expect(window.state == ViewerWindow.State() && window.state.stand == nil)
    }

    // MARK: two windows

    @Test func whatOneWindowOpensClosesTurnsAndMissesIsNotTheOthers() throws {
        let shelf = try shelf([extraction(of: rig.sha, "트리의 뿌리", slide: 1), extraction(of: other, "그래프의 간선", slide: 1)])
        let (one, two) = (shelf.window(), shelf.window())
        one.view(try entry("트리.pdf", in: shelf))
        #expect(two.state == ViewerWindow.State())

        two.view(try entry("그래프.pdf", in: shelf), page: 4)
        two.miss("이 근거를 이 iPad에서 열지 못함")
        two.show(text: true)
        one.turned(page: 2)

        #expect(one.state.open?.subject.name == "트리.pdf")
        #expect(one.state.open?.page == 2)
        #expect(one.state.open?.showsText == false)
        #expect(Self.texts(one) == ["트리의 뿌리"])
        #expect(one.state.missed == nil)
        let before = one.state
        two.close(.view)
        #expect(two.state.open == nil && two.state.text == .none)
        #expect(one.state == before)
    }

    /// The shelf empties the exports folder once, as the app starts; its windows come later (#178).
    @Test func anotherWindowLeavesWhatASaveSheetHasAndReadsAndTidiesNothing() throws {
        let work = Later()
        let shelf = try shelf(run: work.run)
        let one = shelf.window()
        guard case .ready(let file) = try rig.materials().open(rig.sha) else {
            Issue.record("the Blob did not open")
            return
        }
        let copy = one.exportCopy(of: file, name: "트리.pdf")
        let seen = (names: rig.names(), state: shelf.state)

        var two: ViewerWindow? = shelf.window()
        #expect(two?.state == ViewerWindow.State())
        two = nil

        #expect(try Data(contentsOf: copy) == rig.slides)
        #expect(rig.names() == seen.names && shelf.state == seen.state && work.count == 0)
        one.exported(copy)
        #expect(!rig.exists(copy))
    }

    // MARK: saving elsewhere

    @Test func savingAFileLeavesTheOneOpenAsItIs() throws {
        let shelf = try shelf([extraction(of: rig.sha, "트리의 뿌리", slide: 1)])
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        window.turned(page: 3)
        let open = window.state

        window.export(try entry("그래프.pdf", in: shelf))

        #expect(window.state.saving?.subject.name == "그래프.pdf")
        #expect(window.state.saving?.step == .choosing(rig.copy(other)))
        #expect(window.state.saving?.paper == nil)
        #expect(window.state.open == open.open && window.state.text == open.text)
        window.close(.export)
        #expect(window.state == open)
    }

    @Test func aFileThatDidNotComeIsAskedForAgainWhereItWasWanted() throws {
        let shelf = try shelf()
        let window = shelf.window()
        rig.paired.value = false
        window.view(try entry("트리.pdf", in: shelf))
        window.export(try entry("그래프.pdf", in: shelf))
        #expect(window.state.open?.step == .unavailable(.notPaired) && window.state.saving?.step == .unavailable(.notPaired))
        rig.paired.value = true

        window.retry(.export)
        #expect(window.state.saving?.step == .choosing(rig.copy(other)))
        #expect(window.state.open?.step == .unavailable(.notPaired))

        window.retry(.view)
        #expect(window.state.open?.step == .showing(rig.copy(), attempt: 1))
    }

    /// The yes to a large file is for what was asked: the save, not the document open.
    @Test func aLargeFileToSaveComesOnceTheUserSaysYesToIt() throws {
        rig.metered.value = true
        let rows = try [Self.attachment(1, rig.sha, "트리.pdf"), Self.attachment(2, other, "그래프.pdf")]
        let shelf = ShelfModel(
            rows: { rows }, feed: Feed(), files: rig.materials(largeBytes: 100), exports: exports, clearCopies: {}, run: { $0() }
        )
        shelf.reload()
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        window.export(try entry("그래프.pdf", in: shelf))
        let asked = try #require(window.state.open?.step)
        guard case .large = asked, case .large? = window.state.saving?.step else {
            Issue.record("not asked: \(window.state)")
            return
        }

        window.fetchLarge(.export)

        #expect(window.state.saving?.step == .choosing(rig.copy(other)))
        #expect(window.state.open?.step == asked)
    }

    // MARK: a window that is gone

    @Test func aWindowThatIsGoneIsLetGoOfWithItsFetchesAndItsSaveSheets() throws {
        let work = Later()
        let shelf = try shelf(run: work.run)
        guard case .ready(let file) = try rig.materials().open(rig.sha) else {
            Issue.record("the Blob did not open")
            return
        }
        var window: ViewerWindow? = shelf.window()
        weak var gone = window
        window?.view(try entry("그래프.pdf", in: shelf))
        window?.export(try entry("그래프.pdf", in: shelf))
        let copy = try #require(window?.exportCopy(of: file, name: "트리.pdf"))
        try #require(work.count == 3)

        window = nil

        #expect(gone == nil, "work that has not run holds the window")
        #expect(!rig.exists(copy))
        for index in 0..<work.count { work[index]() }
        #expect(!rig.exists(rig.copy(other)), "a file nobody waits for was fetched")
    }

    // MARK: what is open

    /// The press returns while the cache is held, as a pass holds it: its text is read elsewhere.
    @Test func openingADocumentWaitsForNoReadOfTheCache() throws {
        let rows = try [Self.attachment(1, rig.sha, "트리.pdf")]
        let held = DispatchSemaphore(value: 0), isHeld = Box(false), group = DispatchGroup()
        let shelf = ShelfModel(
            rows: { if isHeld.value { held.wait(); held.signal() }; return rows }, feed: Feed(), files: rig.materials(), exports: exports, clearCopies: {},
            run: { work in if isHeld.value { DispatchQueue.global().async(group: group, execute: work) } else { work() } }
        )
        shelf.reload()
        let entry = try entry("트리.pdf", in: shelf)
        isHeld.value = true
        let window = shelf.window(), opened = DispatchSemaphore(value: 0)
        DispatchQueue.global().async { window.view(entry); opened.signal() }
        #expect(opened.wait(timeout: .now() + 5) == .success)
        held.signal()
        #expect(group.wait(timeout: .now() + 30) == .success)
    }

    /// A clear took the copy the viewer was given: it is fetched again, another attempt at the same open.
    @Test func aCopyFoundGoneIsFetchedAgain() throws {
        let shelf = try shelf()
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        #expect(window.state.open?.step == .showing(rig.copy(), attempt: 1))
        try FileManager.default.removeItem(at: rig.copy())

        window.lost()

        #expect(window.state.open?.step == .showing(rig.copy(), attempt: 2) && rig.exists(rig.copy()))
    }

    @Test func whyNothingOpenedIsSaidOnce() throws {
        let window = try shelf().window()
        window.miss("이 근거를 이 iPad에서 열지 못함")
        #expect(window.state.missed == "이 근거를 이 iPad에서 열지 못함")
        window.missedSeen()
        #expect(window.state.missed == nil)
    }

    /// The page of a slide found once another document is open is not where that one goes.
    @Test func thePageOfAnEarlierOpensSlideMovesNoOther() throws {
        let files = rig.materials()
        let model = MaterialsModel(open: { try files.open($0, large: $1, stopped: $2, progress: $3) }, run: { $0() })
        model.cite(blob: rig.sha, name: nil, page: 0, at: .slide(5))
        let first = try #require(model.session).id
        model.cite(blob: other, name: nil, page: 0, at: .slide(2))
        let second = try #require(model.session)

        model.placed(4, in: first)
        #expect(model.session == second)
        model.placed(1, in: second.id)
        #expect(model.session?.place == nil && model.session?.page == 1)
    }

    /// A page the reader turned to asks nothing of the view, and one the bar asks for twice is asked for twice.
    @Test func thePageTheReaderIsOnIsKeptApartFromTheOneAskedFor() throws {
        let shelf = try shelf()
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf), page: 1)
        let first = try #require(window.state.open)
        #expect(first.page == 1 && first.asked.page == 1)

        window.turned(page: 5)
        #expect(window.state.open?.page == 5 && window.state.open?.asked == first.asked)

        window.go(to: 1)
        let second = try #require(window.state.open)
        #expect(second.page == 5 && second.asked.page == 1 && second.asked != first.asked)
        window.go(to: 1)
        #expect(window.state.open?.asked != second.asked)
    }

    /// The same document opened again is another open, and its handwriting is the same; what is no PDF has none.
    @Test func eachOpenIsAnotherAndSaysWhatItsHandwritingIsOn() throws {
        let shelf = try shelf()
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        let first = try #require(window.state.open)
        window.show(text: true)
        window.open(.page(blob: rig.sha, page: 6), name: "트리.pdf")
        let second = try #require(window.state.open)
        #expect(first.id != second.id && first.paper == rig.sha && second.paper == rig.sha)
        #expect(second.page == 6 && !second.showsText && first.asked != second.asked)

        window.open(.media(blob: other, offsetMs: 400), name: nil, mediaType: "audio/mp4")
        #expect(window.state.open?.place == .time(ms: 400, mediaType: "audio/mp4") && window.state.open?.paper == nil)
        window.open(.picture(blob: other), name: nil)
        #expect(window.state.open?.place == .picture && window.state.open?.paper == nil)
    }

    /// Whoever hears of a change finds the open whole: what it is of, and what it shows.
    @Test func anOpenIsToldOfWithItsPlace() throws {
        let window = try shelf().window()
        let seen = Box<[Session?]>([])
        window.changed = { [weak window] in seen.value.append(window?.state.open) }

        window.open(.media(blob: other, offsetMs: 400), name: nil, mediaType: "audio/mp4")

        let told = seen.value.compactMap(\.self)
        #expect(!told.isEmpty && told.allSatisfy { $0.place == .time(ms: 400, mediaType: "audio/mp4") && $0.subject.viewedBlob == other })
    }

    @Test(arguments: [true, false]) func aSlideGoesToItsPageOnceTheTextAndThePagesAreKnown(pagesFirst: Bool) throws {
        let work = Later()
        let shelf = try shelf([extraction(of: rig.sha, "끝 장", slide: 7)], run: work.run)
        let window = shelf.window()
        window.open(.slide(blob: rig.sha, slide: 5), name: nil)
        try #require(work.count == 2)
        let asked = try #require(window.state.open).asked

        if pagesFirst { window.opened(pages: 7) } else { work[1]() }
        #expect(window.state.open?.place == .slide(5) && window.state.open?.page == 0)
        if pagesFirst { work[1]() } else { window.opened(pages: 7) }

        #expect(window.state.open?.place == nil && window.state.open?.page == 4)
        #expect(window.state.open?.asked.page == 4 && window.state.open?.asked != asked)
    }

    @Test func aSlideOfARenditionWithOtherPagesStaysAtTheStart() throws {
        let shelf = try shelf([extraction(of: rig.sha, "끝 장", slide: 7)])
        let window = shelf.window()
        window.open(.slide(blob: rig.sha, slide: 5), name: nil)
        let asked = window.state.open?.asked

        window.opened(pages: 9)

        #expect(window.state.open?.place == nil && window.state.open?.page == 0 && window.state.open?.asked == asked)
    }

    /// As a file of a type the app does not open: the one open stays, its text too.
    @Test func whatOpensNothingLeavesTheOneOpen() throws {
        let zip = Rows.sha("9")
        let shelf = try shelf([Self.attachment(3, zip, "실습.zip", "application/zip"), extraction(of: rig.sha, "트리의 뿌리", slide: 1)])
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        let before = window.state

        window.view(try entry("실습.zip", in: shelf))
        window.open(.slide(blob: zip, slide: 2), name: nil)

        #expect(window.state == before)
    }

    // MARK: the text of the file open

    @Test func theTextOfAnEarlierFileThatEndsLastDoesNotReplaceTheTextOfTheFileOpenNow() throws {
        let work = Later()
        let shelf = try shelf([extraction(of: rig.sha, "앞 문서", slide: 3), extraction(of: other, "지금 문서", slide: 7)], run: work.run)
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        window.view(try entry("그래프.pdf", in: shelf))
        try #require(work.count == 4)

        work[3]()
        work[1]()

        #expect(Self.texts(window) == ["지금 문서"])
    }

    @Test func theTextOfAFileClosedBeforeItEndsIsDropped() throws {
        let work = Later()
        let shelf = try shelf([extraction(of: rig.sha, "닫은 문서", slide: 1)], run: work.run)
        let window = shelf.window()
        window.view(try entry("트리.pdf", in: shelf))
        try #require(work.count == 2)

        window.close(.view)
        work[1]()

        #expect(window.state == ViewerWindow.State())
    }

    // MARK: the transcript of the recording open

    @Test func aSegmentsTranscriptIsReadAndOneWithoutIsMissing() throws {
        let segment = Rows.sha("a")
        let window = try shelf([transcript(of: segment, "들은 말")]).window()

        window.open(.media(blob: segment, offsetMs: 0), name: nil)
        #expect(Self.lines(window) == ["들은 말"])

        window.open(.media(blob: Rows.sha("b"), offsetMs: 0), name: nil)
        #expect(window.state.transcript == .missing)
    }

    @Test func theTranscriptOfAnEarlierSegmentThatEndsLastIsDropped() throws {
        let work = Later()
        let (first, second) = (Rows.sha("a"), Rows.sha("b"))
        let window = try shelf([transcript(of: first, "앞"), transcript(of: second, "지금")], run: work.run).window()
        window.open(.media(blob: first, offsetMs: 0), name: nil)
        window.open(.media(blob: second, offsetMs: 0), name: nil)
        try #require(work.count == 4)

        work[3]()
        work[1]()

        #expect(Self.lines(window) == ["지금"])
    }

    @Test func theTranscriptOfARecordingClosedBeforeItEndsIsDropped() throws {
        let work = Later()
        let segment = Rows.sha("a")
        let window = try shelf([transcript(of: segment, "닫음")], run: work.run).window()
        window.open(.media(blob: segment, offsetMs: 0), name: nil)
        try #require(work.count == 2)

        window.close(.view)
        work[1]()

        #expect(window.state.transcript == .none)
    }

    // MARK: the sound

    /// #178 decision 5: only the window last pressed sounds.
    @Test func theOnePlayedLastSilencesTheOneBeforeAndNoOther() {
        let desk = SoundDesk()
        let (one, two, three) = (UUID(), UUID(), UUID())
        let silenced = Box<[UUID]>([])
        func play(_ player: UUID) { desk.take(player) { silenced.value.append(player) } }

        play(one)
        play(one)
        #expect(silenced.value.isEmpty, "it silenced itself")
        play(two)
        #expect(silenced.value == [one])
        play(three)
        #expect(silenced.value == [one, two])
        play(one)
        #expect(silenced.value == [one, two, three])

        desk.release(three)
        play(two)
        #expect(silenced.value == [one, two, three, one])
        desk.release(two)
        play(three)
        #expect(silenced.value == [one, two, three, one], "one that is gone was silenced")
    }
}
