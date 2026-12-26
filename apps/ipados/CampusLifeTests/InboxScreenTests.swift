import CampusLifeKit
import Foundation
import Testing
import Wire

@testable import CampusLife

/// The Inbox screen (#16 PR8 decision 12), as Android's InboxScreenTest checks it below the drawing: what a card says, the
/// badge, and the evidence that opens a page. The rules under it are the kit's (InboxModelTests).
@MainActor
final class InboxScreenTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
    static let sha = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"

    let root: URL
    let db: StoreDatabase
    let sync: SyncStore
    let review: Review
    let now: StoreWork
    var rev: Int64 = 0

    init() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: "inbox-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let db = try StoreDatabase(path: root.appending(path: "store.db").path)
        let files = BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory))
        let copies = HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 })
        let sync = SyncStore(
            db: db, files: files, copies: copies,
            deviceID: { nil },
            now: { try! Instant(parsing: "2026-03-02T01:00:00.000Z") }
        )
        try sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        self.root = root
        self.db = db
        self.sync = sync
        review = Review(db: db, files: files, copies: copies)
        now = StoreWork(gate: Ungated(), run: { $0() })
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    func screen(_ work: StoreWork? = nil) -> InboxScreen {
        InboxScreen(
            review: review, excerpts: Excerpts(open: { _, _, _ in .unavailable(.offline) }, clears: { 0 }),
            work: work ?? now, fetch: now
        )
    }

    func pull(_ entity: EntityName, _ data: [String: JSONValue]) throws -> String {
        guard case .string(let id)? = data["id"] else { throw StoreError.refused("no id") }
        rev += 1
        try sync.beginPull()
        let page = ChangesPage(
            hubID: Self.hub, epoch: Self.epoch, changes: [Change(entity: entity, id: id, rev: rev, deleted: false, data: data)],
            nextSince: rev, hasMore: false
        )
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
        return id
    }

    func suggestion(
        _ proposed: [String: JSONValue], action: String = "create_item", id: String = UUID().uuidString.lowercased(),
        evidence: [JSONValue] = [], conflictsWith: [String]? = nil, state: String = "open"
    ) throws -> String {
        var row: [String: JSONValue] = [
            "id": .string(id), "source_artifact_id": .string("7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"), "action": .string(action),
            "proposed": .object(proposed), "evidence": .array(evidence), "fingerprint": .string(Self.sha), "state": .string(state),
        ]
        if let conflictsWith { row["conflicts_with"] = .array(conflictsWith.map { .string($0) }) }
        return try pull(.suggestion, row)
    }

    static func note(_ title: String) -> [String: JSONValue] {
        ["kind": .string("note"), "title": .string(title), "fields": .object([:])]
    }

    func card(_ screen: InboxScreen, _ id: String) throws -> Review.Card {
        try #require(screen.state.shown?.card(id))
    }

    @Test func aCardWaitingToBeSentIsLockedAndARefusedOneIsDecidedAgain() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()

        screen.accept(try card(screen, id))

        #expect(try card(screen, id).decision == .sending)
        #expect(!screen.state.decides(try card(screen, id)))
        #expect(screen.state.pressed.isEmpty)

        let batch = try sync.nextBatch()
        try sync.onResults(batch.map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: .schema) })
        screen.reload()

        let refused = try card(screen, id)
        #expect(screen.state.decides(refused))
        #expect(CardRow.line(refused.decision)?.hasPrefix("Hub가 받지 않았습니다") == true)
    }

    /// #16 PR8 decision 12: a card whose pair was accepted says so, and is still decided on its own.
    @Test func aCardWhosePairWasAcceptedSaysSo() throws {
        let first = UUID().uuidString.lowercased()
        let second = UUID().uuidString.lowercased()
        _ = try suggestion(Self.note("시험 3월 20일"), id: first, conflictsWith: [second])
        _ = try suggestion(Self.note("시험 3월 27일"), id: second, conflictsWith: [first])
        let screen = screen()
        screen.reload()
        #expect(CardRow.pairLine(try card(screen, first)) == "이 제안과 맞지 않는 제안이 함께 있습니다. 하나씩 결정하세요.")

        screen.accept(try card(screen, second))

        #expect(CardRow.pairLine(try card(screen, first)) == "짝을 수락함")
        #expect(screen.state.decides(try card(screen, first)))
    }

    /// #17 decision 17: what the card promises is what the Hub does with the ink it has, and it says so only until decided.
    @Test func aCarrySaysWhatGoesWhatIsThereAndWhatItDoesNotNotice() throws {
        let (old, new) = (String(repeating: "0a", count: 32), String(repeating: "0b", count: 32))
        let id = try suggestion(["from": .string(old), "to": .string(new)], action: "carry_ink")
        let screen = screen()
        screen.reload()
        #expect(CardRow.title(try card(screen, id)) == "필기 이월: 옛 판 이름 없는 파일 → 새 판 이름 없는 파일")
        let none = CardRow.carryLines(try card(screen, id))
        #expect(none.count == 1 && none.first?.hasPrefix("Hub에서 받은 옛 판의 필기가 없습니다.") == true)

        for (pdf, page) in [(old, Int64(1)), (old, 2), (new, 2)] {
            _ = try pull(.annotationLayer, [
                "id": .string(UUID().uuidString.lowercased()), "target_blob_sha256": .string(pdf), "page_number": .integer(page),
                "author_device_id": .string("6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"), "rev": .integer(1), "drawing_blob": .string(Self.sha),
                "strokes_blob": .string(Self.sha), "has_ink": .bool(true),
            ])
        }
        screen.reload()

        let lines = CardRow.carryLines(try card(screen, id))
        #expect(lines.count == 4)
        #expect(lines.first == "옛 판의 필기 2쪽을 새 판의 같은 쪽에 복사합니다. 옛 판의 필기는 그대로 남습니다.")
        #expect(lines.dropFirst().first == "그 가운데 1쪽은 새 판에 이미 필기가 있습니다. 그 필기는 바뀌지 않고, 두 필기가 함께 보입니다.")
        #expect(lines[2] == Self.policy)
        #expect(lines.last?.hasPrefix("쪽 번호만 맞춥니다.") == true)

        // handwriting of this iPad's on the old edition, on its way and refused
        var carry = try #require(try card(screen, id).carry)
        carry.isUnsent = true
        carry.isRefused = true
        let ways = CardRow.lines(of: carry)
        #expect(ways.count == 6)
        #expect(ways[2].hasSuffix("수락하면 그 필기를 먼저 보내고, Hub가 받은 것은 함께 복사합니다."))
        #expect(ways[3].contains("다시 저장한 뒤에 수락해야 함께 복사됩니다."))
        carry.pages = 0
        #expect(CardRow.lines(of: carry) == [ways[2], ways[3], Self.policy])
        carry.isUnsent = false
        #expect(!CardRow.lines(of: carry).contains(Self.policy), "nothing goes")

        screen.accept(try card(screen, id))
        #expect(CardRow.carryLines(try card(screen, id)).isEmpty)
    }

    private static let policy = "수락하면 새 판의 필기는 전부터 있던 것까지 옛 판의 정책도 따릅니다. 옛 판을 완전히 지워도 그때의 정책이 남고, 나중에 느슨하게 할 수 없습니다."

    /// "보내는 중" alone does not say why the accept stays while other changes go.
    @Test func anAcceptedCarryThatWaitsForHandwritingSaysSo() throws {
        let (old, new) = (String(repeating: "0a", count: 32), String(repeating: "0b", count: 32))
        let id = try suggestion(["from": .string(old), "to": .string(new)], action: "carry_ink")
        let ink = Handwriting(
            db: db, files: BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory)),
            copies: HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 }), deviceID: { nil }
        )
        let points = [StrokePoint(x: 0.1, y: 0.1), StrokePoint(x: 0.2, y: 0.2)]
        let strokes = Strokes(
            pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: [Stroke(ink: .pen, color: "#000000ff", width: 2, points: points)]
        )
        _ = try ink.save(strokes, drawing: Data("synthetic drawing".utf8), on: InkPage(target: old, number: 1), from: nil)
        let screen = screen()
        screen.reload()

        screen.accept(try card(screen, id))

        let sent = try card(screen, id)
        #expect(CardRow.line(sent.decision) == "보내는 중")
        #expect(CardRow.carryLines(sent) == ["옛 판의 필기를 먼저 보내는 중입니다. 그다음에 수락을 보냅니다. 그동안 두 판에 쓰는 필기는 이 iPad에 두었다가 수락 다음에 보냅니다."])
    }

    /// #16 PR8c review: a card with no pair says nothing of one.
    @Test func aCardWithoutAPairSaysNothingOfOne() throws {
        let id = try suggestion(Self.note("메모"))
        let screen = screen()
        screen.reload()

        #expect(CardRow.pairLine(try card(screen, id)) == nil)
    }

    /// #16 PR8c review: the sidebar's Inbox row counts what waits in the Inbox; the other rows count their own.
    @Test func theInboxRowsBadgeIsWhatWaitsInTheInbox() throws {
        _ = try suggestion(Self.note("메모 1"))
        _ = try suggestion(Self.note("메모 2"))
        let screen = screen()
        screen.reload()

        #expect(SidebarSection.inbox.badge(inbox: screen.state.waiting, cards: 3, conflicts: 5, rejected: 7) == 2)
        #expect(SidebarSection.cards.badge(inbox: screen.state.waiting, cards: 3, conflicts: 5, rejected: 7) == 3)
        #expect(SidebarSection.conflicts.badge(inbox: screen.state.waiting, cards: 3, conflicts: 5, rejected: 7) == 5)
        #expect(SidebarSection.rejected.badge(inbox: screen.state.waiting, cards: 3, conflicts: 5, rejected: 7) == 7)
        #expect(SidebarSection.materials.badge(inbox: screen.state.waiting, cards: 3, conflicts: 5, rejected: 7) == 0)
    }

    struct Locked: StoreGate {
        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            throw StoreError.refused("잠김")
        }
    }

    /// #16 PR8c review: an Inbox that cannot be read says so, not that something was not sent.
    @Test func aReadThatFailsIsNotToldAsASendThatFailed() {
        let screen = screen(StoreWork(gate: Locked(), run: { $0() }))
        screen.reload()

        guard case .unread? = screen.state.notice else {
            Issue.record("notice \(String(describing: screen.state.notice))")
            return
        }
    }

    // MARK: excerpts

    final class Clears: @unchecked Sendable {
        var value: Int64 = 0
    }

    final class Opens: @unchecked Sendable {
        var count = 0
        var offlineFirst: Int
        init(offlineFirst: Int) { self.offlineFirst = offlineFirst }
    }

    /// An extraction body with one block, written where an open finds it.
    func extraction(_ text: String) throws -> URL {
        let file = root.appending(path: "body-\(UUID().uuidString).json")
        let id = String(repeating: "0", count: 64)
        try Data(#"{"blob":"\#(Self.sha)","blocks":[{"block_type":"paragraph","id":"\#(id)","refs":[],"text":"\#(text)"}],"extractor":{"id":"html","params":{},"version":"1"},"v":1}"#.utf8)
            .write(to: file)
        return file
    }

    func ask(_ extraction: String = "e") -> Excerpts.Ask {
        Excerpts.Ask(snapshot: Self.sha, extraction: Excerpts.Extraction(id: extraction, body: Self.sha), at: nil)
    }

    /// #16 PR8c review, counterexample 2 (decision 12, the clears): what a cleared copy said is not shown after the
    /// clear; the screen keeps none of it.
    @Test func anExcerptReadBeforeAClearIsNotShownAfterIt() throws {
        let file = try extraction("본문")
        let clears = Clears()
        let screen = InboxScreen(
            review: review, excerpts: Excerpts(open: { _, _, _ in .ready(file) }, clears: { clears.value }), work: now, fetch: now
        )
        let ask = ask()
        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))

        clears.value += 1

        #expect(screen.excerpt(of: ask) == nil)
        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))
    }

    /// #16 PR8c re-review: a clear that lands while an excerpt is read (another window's "내려받은 자료 지우기") must not
    /// leave the evidence in view drawn as coming, with nothing asking again: Evidence asks only on appear.
    @Test func anExcerptReadAcrossAClearDoesNotStayComing() throws {
        let file = try extraction("본문")
        let clears = Clears()
        final class Count: @unchecked Sendable { var opened = 0 }
        let count = Count()
        let screen = InboxScreen(
            review: review,
            excerpts: Excerpts(open: { _, _, _ in
                count.opened += 1
                if count.opened == 1 { clears.value += 1 }   // the copies are cleared while this body is on its way
                return .ready(file)
            }, clears: { clears.value }),
            work: now, fetch: now
        )
        let ask = ask()

        screen.appeared(ask)

        #expect(screen.excerpt(of: ask) != nil)
        // As gone as the copies it was read from, and asked again by "다시 시도" or the next appearance.
        #expect(screen.excerpt(of: ask) == .unavailable(.cleared))
        #expect(InboxScreen.retries(.cleared))
        screen.appeared(ask)
        #expect(count.opened == 2)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))
    }

    /// #16 PR8c review: an excerpt that did not come is asked again when its evidence comes into view again, and one
    /// that came is not read again.
    @Test func anExcerptThatDidNotComeIsAskedAgainWhenItsEvidenceAppearsAgain() throws {
        let file = try extraction("본문")
        let opens = Opens(offlineFirst: 1)
        let screen = InboxScreen(
            review: review,
            excerpts: Excerpts(open: { _, _, _ in
                opens.count += 1
                return opens.count <= opens.offlineFirst ? .unavailable(.offline) : .ready(file)
            }, clears: { 0 }),
            work: now, fetch: now
        )
        let ask = ask()

        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .unavailable(.offline))
        #expect(InboxScreen.asksAgain(screen.excerpt(of: ask)))

        screen.appeared(ask)
        #expect(screen.excerpt(of: ask) == .shown(text: "본문", cut: false, missed: false))
        screen.appeared(ask)
        #expect(opens.count == 2)
    }

    @Test func onlyTheReasonsARetryMendsAreAskedAgain() {
        #expect(MaterialFiles.Reason.allCases.filter(InboxScreen.retries) == [.offline, .damaged, .cleared])
        #expect(!InboxScreen.asksAgain(.unavailable(.notOnHub)))
        #expect(!InboxScreen.asksAgain(.large(bytes: 1)))
        #expect(!InboxScreen.asksAgain(.coming))
    }

    /// #16 PR8c review: the screen shows no more of the asks than Excerpts keeps, its last 256.
    @Test func theScreenShowsNoMoreExcerptsThanExcerptsKeeps() throws {
        let file = try extraction("본문")
        let screen = InboxScreen(
            review: review, excerpts: Excerpts(open: { _, _, _ in .ready(file) }, clears: { 0 }), work: now, fetch: now
        )
        let first = ask("e-0")
        screen.appeared(first)
        #expect(screen.excerpt(of: first) != nil)

        for index in 1...Excerpts.kept {
            screen.appeared(ask("e-\(index)"))
        }

        #expect(screen.excerpt(of: first) == nil)
        #expect(screen.excerpt(of: ask("e-\(Excerpts.kept)")) != nil)
    }

    /// #16 PR8 decision 12: evidence opens a page in "Hub의 자료" only for a pdf_page, as on Android.
    @Test func onlyAPDFPageOpens() {
        #expect(InboxScreen.opens(.pdfPage(blob: Self.sha, page: 2, box: nil)))
        #expect(!InboxScreen.opens(.docPath(blob: Self.sha, headingPath: ["제목"], blockIndex: 0)))
        #expect(!InboxScreen.opens(.webSnapshot(blob: Self.sha, url: "https://example.invalid/", anchor: nil)))
        #expect(!InboxScreen.opens(.slide(blob: Self.sha, slide: 3, shape: nil)))
        #expect(!InboxScreen.opens(.document(blob: Self.sha)))
    }
}
