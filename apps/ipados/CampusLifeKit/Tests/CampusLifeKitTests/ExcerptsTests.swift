import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// A web snapshot's text as an Inbox card cites it (#76 PR3 decision 2, #16 PR8 decision 12), case for case with
/// Android's data/ExcerptsTest: the body of the extraction the card names, fetched through MaterialFiles, the cited block
/// or the head, within the cap, and kept until a newer extraction or a clear.
final class ExcerptsTests {
    static let page = Data("<html><body><h1>2026 장학금 공지</h1><p>신청은 3월 16일까지입니다.</p></body></html>".utf8)
    static let snapshot = FakeHub.digest(page)
    static let other = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    static let extractionID = "8d9f7780-8536-41ef-855c-f18ad2fa1bf8"
    static let olderID = "1e2f3a4b-5c6d-4e7f-8a9b-0c1d2e3f4a5b"
    static let newerID = "2f3a4b5c-6d7e-4f8a-9b0c-1d2e3f4a5b6c"

    let rig: MaterialRig
    /// How many times the copies were cleared, as HubCopies.clears counts.
    let clears = Box<Int64>(0)
    /// The current extraction of snapshot, as Review puts it on a card.
    var current = Excerpts.Extraction(id: ExcerptsTests.extractionID, body: "")
    var blocks = 0

    init() throws {
        rig = try MaterialRig()
        rig.hub.stored[Self.snapshot] = Self.page
    }

    func excerpts(_ materials: MaterialFiles? = nil) -> Excerpts {
        let materials = materials ?? rig.materials()
        let clears = clears
        return Excerpts(open: { try materials.open($0, large: $1, progress: $2) }, clears: { clears.value })
    }

    /// An extraction id of snapshot whose body is body, on the Hub: from now on the current one.
    @discardableResult
    func extracted(_ body: Data, id: String = ExcerptsTests.extractionID) -> String {
        let sha = FakeHub.digest(body)
        rig.hub.stored[sha] = body
        current = Excerpts.Extraction(id: id, body: sha)
        return sha
    }

    func excerpt(_ ask: Excerpts.Ask, _ of: Excerpts? = nil) throws -> Excerpt {
        try (of ?? excerpts()).of(ask)
    }

    var head: Excerpts.Ask { Excerpts.Ask(snapshot: Self.snapshot, extraction: current, at: nil) }

    func at(_ path: Locator) -> Excerpts.Ask {
        Excerpts.Ask(snapshot: Self.snapshot, extraction: current, at: path)
    }

    static func docPath(_ headings: [String], _ index: UInt64, blob: String = ExcerptsTests.snapshot) -> Locator {
        .docPath(blob: blob, headingPath: headings, blockIndex: index)
    }

    /// A block as the html extractor writes one: its keys in canonical order, a doc_path ref on the snapshot.
    func block(_ text: String, _ headings: [String], _ index: Int, type: String = "paragraph") -> String {
        blocks += 1
        let path = headings.map { "\"\($0)\"" }.joined(separator: ",")
        let payload = type == "heading" ? #","payload":{"level":1}"# : ""
        let id = String(repeating: "0", count: 60) + String(format: "%04x", blocks)
        return #"{"block_type":"\#(type)","id":"\#(id)"\#(payload),"refs":[{"block_index":\#(index),"blob":"\#(Self.snapshot)","#
            + #""heading_path":[\#(path)],"kind":"doc_path","v":1}],"text":"\#(text)"}"#
    }

    func body(_ blocks: String...) -> Data {
        Data(#"{"blob":"\#(Self.snapshot)","blocks":[\#(blocks.joined(separator: ","))],"extractor":{"id":"html","params":{},"version":"1"},"v":1}"#.utf8)
    }

    @Test func aWebSnapshotsExcerptIsTheHeadOfItsExtractionWhoseBodyIsFetchedFromTheHub() throws {
        let sha = extracted(body(block("2026 장학금 공지", [], 0, type: "heading"), block("신청은 3월 16일까지입니다.", ["2026 장학금 공지"], 0)))

        #expect(try excerpt(head) == .shown(text: "2026 장학금 공지\n신청은 3월 16일까지입니다.", cut: false, missed: false))
        #expect(rig.downloads(sha).count == 1)
        #expect(rig.downloads(Self.snapshot).isEmpty)
    }

    @Test func aDocPathOnASnapshotShowsTheBlockItNames() throws {
        extracted(body(
            block("2026 장학금 공지", [], 0, type: "heading"),
            block("첫 문단", ["2026 장학금 공지"], 0),
            block("제출 서류는 성적증명서입니다.", ["2026 장학금 공지", "제출 서류"], 1)
        ))

        #expect(try excerpt(at(Self.docPath(["2026 장학금 공지", "제출 서류"], 1))) == .shown(text: "제출 서류는 성적증명서입니다.", cut: false, missed: false))
    }

    @Test func aDocPathNoBlockOfTheExtractionNamesShowsTheHead() throws {
        extracted(body(block("머리 문단", [], 0), block("둘째 문단", [], 1)))

        #expect(try excerpt(at(Self.docPath(["없는 제목"], 7))) == .shown(text: "머리 문단\n둘째 문단", cut: false, missed: true))
    }

    @Test func aLongTextShowsOnlyUpToTheCapAndSaysItWasCut() throws {
        let long = String(repeating: "가나다라마바사아자차", count: Excerpts.chars)
        extracted(body(block(long, [], 0), block("뒤 문단", [], 1)))

        #expect(try excerpt(head) == .shown(text: String(long.prefix(Excerpts.chars)), cut: true, missed: false))
    }

    /// #16 PR8c review: a text of exactly the cap is shown whole, as Android's `text.length <= CHARS` keeps it.
    @Test func aTextOfExactlyTheCapIsNotCut() throws {
        extracted(body(block(String(repeating: "가", count: Excerpts.chars), [], 0)))

        #expect(try excerpt(head) == .shown(text: String(repeating: "가", count: Excerpts.chars), cut: false, missed: false))
    }

    @Test func aCitedBlockLongerThanTheCapShowsOnlyUpToTheCap() throws {
        let long = String(repeating: "제출 서류 안내 ", count: Excerpts.chars)
        extracted(body(block("머리", [], 0), block(long, ["서류"], 0)))

        #expect(try excerpt(at(Self.docPath(["서류"], 0))) == .shown(text: String(long.prefix(Excerpts.chars)), cut: true, missed: false))
    }

    @Test func offlineSaysWhyAndNothingIsShown() throws {
        extracted(body(block("본문", [], 0)))
        rig.hub.once({ _ in true }, FakeHub.cut)

        #expect(try excerpt(head) == .unavailable(.offline))
    }

    @Test func bytesThatDoNotHashToTheBodysSHA256AreDamagedAndNeverShown() throws {
        let sha = extracted(body(block("본문", [], 0)))
        rig.hub.stored[sha] = body(block("바뀐 본문", [], 0))

        #expect(try excerpt(head) == .unavailable(.damaged))
    }

    @Test func aBodyThatIsNotAnExtractionsTextShowsNothing() throws {
        extracted(Data("<html><body>본문</body></html>".utf8))

        #expect(try excerpt(head) == .nothing)
    }

    @Test func aLargeBodyOverAMeteredNetworkIsNotFetchedUntilTheUserSaysYes() throws {
        extracted(body(block("본문", [], 0)))
        rig.metered.value = true
        let of = excerpts(rig.materials(largeBytes: 10))

        guard case .large = try of.of(head) else {
            Issue.record("a large body came without a yes")
            return
        }
        #expect(of.kept(head) == nil)
        #expect(try of.of(head, large: true) == .shown(text: "본문", cut: false, missed: false))
    }

    @Test func webSnapshotAndDocPathOnAnExtractedSnapshotHaveAnExcerptNoOtherKindDocumentOrSnapshotDoes() throws {
        let snapshots = [Self.snapshot: Snapshot(finalURL: "https://example.invalid/notice", mediaType: "text/html", fetchedAt: try Instant(parsing: "2026-03-02T01:00:00.000Z"))]
        let extraction = Excerpts.Extraction(id: Self.extractionID, body: String(repeating: "ab", count: 32))
        let extractions = [Self.snapshot: extraction, Self.other: Excerpts.Extraction(id: Self.olderID, body: String(repeating: "cd", count: 32))]
        let web = Locator.webSnapshot(blob: Self.snapshot, url: "https://example.invalid/notice", anchor: "s2")
        let onPage = Self.docPath(["제목"], 2)

        #expect(Excerpts.ask(web, snapshots: snapshots, extractions: extractions) == Excerpts.Ask(snapshot: Self.snapshot, extraction: extraction, at: nil))
        #expect(Excerpts.ask(onPage, snapshots: snapshots, extractions: extractions) == Excerpts.Ask(snapshot: Self.snapshot, extraction: extraction, at: onPage))
        #expect(Excerpts.ask(Self.docPath(["제목"], 2, blob: Self.other), snapshots: snapshots, extractions: extractions) == nil)
        #expect(Excerpts.ask(.pdfPage(blob: Self.snapshot, page: 1, box: nil), snapshots: snapshots, extractions: extractions) == nil)
        #expect(Excerpts.ask(.document(blob: Self.snapshot), snapshots: snapshots, extractions: extractions) == nil)
        #expect(Excerpts.ask(web, snapshots: snapshots, extractions: [:]) == nil)
        #expect(Excerpts.ask(onPage, snapshots: snapshots, extractions: [:]) == nil)
    }

    @Test func aCitedBlockPastTheBytesReadShowsTheHead() throws {
        let filler = String(repeating: "가", count: 200_000)
        extracted(body(block("머리 문단", [], 0), block(filler, ["본문"], 0), block(filler, ["본문"], 1), block("인용한 문단", ["끝"], 0)))

        guard case .shown(let text, let cut, let missed) = try excerpt(at(Self.docPath(["끝"], 0))) else {
            Issue.record("no excerpt")
            return
        }
        #expect(text.hasPrefix("머리 문단\n"))
        #expect(cut)
        #expect(missed)
    }

    @Test func aCutNeverSplitsASurrogatePair() throws {
        let long = String(repeating: "가", count: Excerpts.chars - 1) + "😀" + String(repeating: "나", count: 10)
        extracted(body(block(long, [], 0)))

        #expect(try excerpt(head) == .shown(text: String(repeating: "가", count: Excerpts.chars - 1), cut: true, missed: false))
    }

    @Test func aCutNeverSplitsAGrapheme() throws {
        let family = "👨\u{200D}👩\u{200D}👧"
        let long = String(repeating: "가", count: Excerpts.chars - 3) + family + String(repeating: "나", count: 10)
        extracted(body(block(long, [], 0)))

        #expect(try excerpt(head) == .shown(text: String(repeating: "가", count: Excerpts.chars - 3), cut: true, missed: false))
    }

    @Test func aBodyWhoseBytesAreNotUTF8ShowsNothing() throws {
        var bad = body(block("본문", [], 0))
        let at = try #require(bad.firstIndex(of: 0xEB))
        bad[at] = 0xFF
        extracted(bad)

        #expect(try excerpt(head) == .nothing)
    }

    @Test func anExcerptIsReadOnceForItsExtractionAndAgainOnlyForANewerOne() throws {
        extracted(body(block("본문", [], 0)))
        let materials = rig.materials()
        let opened = Box(0)
        let of = Excerpts(open: { sha, large, progress in
            opened.value += 1
            return try materials.open(sha, large: large, progress: progress)
        }, clears: { [clears] in clears.value })

        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))
        #expect(of.kept(head) == .shown(text: "본문", cut: false, missed: false))
        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))
        #expect(opened.value == 1)

        extracted(body(block("고친 본문", [], 0)), id: Self.newerID)

        #expect(try excerpt(head, of) == .shown(text: "고친 본문", cut: false, missed: false))
        #expect(opened.value == 2)
    }

    @Test func aCopyGoneBeforeItWasReadIsFetchedAgainOnce() throws {
        extracted(body(block("본문", [], 0)))
        let materials = rig.materials()
        let gone = rig.root.appending(path: "gone")
        let opened = Box(0)
        let of = Excerpts(open: { sha, large, progress in
            opened.value += 1
            return opened.value == 1 ? .ready(gone) : try materials.open(sha, large: large, progress: progress)
        }, clears: { [clears] in clears.value })

        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))
        #expect(opened.value == 2)
    }

    @Test func aCopyGoneAgainAfterItWasFetchedAgainSaysItWasCleared() throws {
        extracted(body(block("본문", [], 0)))
        let gone = rig.root.appending(path: "gone")
        let opened = Box(0)
        let of = Excerpts(open: { _, _, _ in
            opened.value += 1
            return .ready(gone)
        }, clears: { [clears] in clears.value })

        #expect(try excerpt(head, of) == .unavailable(.cleared))
        #expect(opened.value == 2)
    }

    @Test func aBodyTheCapCutsBetweenTwoCharactersShowsTheHead() throws {
        let filler = String(repeating: "a", count: 600_000)
        extracted(body(block("머리 문단", [], 0), block(filler, ["본문"], 0), block(filler, ["본문"], 1), block("인용한 문단", ["끝"], 0)))

        guard case .shown(let text, let cut, let missed) = try excerpt(at(Self.docPath(["끝"], 0))) else {
            Issue.record("no excerpt")
            return
        }
        #expect(text.hasPrefix("머리 문단\n"))
        #expect(cut)
        #expect(missed)
    }

    @Test func whatANewerExtractionReplacedIsNotKeptForItsCard() throws {
        extracted(body(block("본문", [], 0)))
        let of = excerpts()
        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))

        let before = head
        extracted(body(block("고친 본문", [], 0)), id: Self.newerID)

        #expect(of.kept(head) == nil)
        #expect(of.kept(before) == .shown(text: "본문", cut: false, missed: false))
    }

    @Test func aClearOfTheCopiesForgetsWhatWasRead() throws {
        extracted(body(block("본문", [], 0)))
        let of = excerpts()
        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))

        clears.value += 1

        #expect(of.kept(head) == nil)
        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))
    }

    /// #16 PR8 decision 12 (clear 세대), the store side: what was read while the copies were cleared is not kept.
    @Test func whatWasReadWhileTheCopiesWereClearedIsNotKept() throws {
        extracted(body(block("본문", [], 0)))
        let materials = rig.materials()
        let clears = clears
        let of = Excerpts(open: { sha, large, progress in
            let opened = try materials.open(sha, large: large, progress: progress)
            clears.value += 1                      // "내려받은 자료 지우기" lands while the body is read
            return opened
        }, clears: { [clears] in clears.value })

        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))
        #expect(of.kept(head) == nil)
    }

    @Test func anExcerptThatDidNotComeIsAskedAgainAndComesOnceTheHubAnswers() throws {
        extracted(body(block("본문", [], 0)))
        rig.hub.once({ _ in true }, FakeHub.cut)
        let of = excerpts()

        #expect(try excerpt(head, of) == .unavailable(.offline))
        #expect(of.kept(head) == nil)
        #expect(try excerpt(head, of) == .shown(text: "본문", cut: false, missed: false))
    }

    @Test func aWebSnapshotsLongHeadIsItsHeadNotADocPathThatMissed() throws {
        let long = String(repeating: "가나다라마바사아자차", count: Excerpts.chars)
        extracted(body(block(long, [], 0)))

        #expect(try excerpt(head) == .shown(text: String(long.prefix(Excerpts.chars)), cut: true, missed: false))
    }

    /// #16 PR8 decision 12: at most Excerpts.kept asks are kept, the least lately used dropped first.
    @Test func atMost256AsksAreKeptTheLeastLatelyUsedDroppedFirst() throws {
        let file = rig.root.appending(path: "body.json")
        try body(block("본문", [], 0)).write(to: file)
        let of = Excerpts(open: { _, _, _ in .ready(file) }, clears: { 0 })
        let asks = (0...Excerpts.kept).map { n in
            Excerpts.Ask(snapshot: Self.snapshot, extraction: Excerpts.Extraction(id: "\(n)", body: Self.other), at: nil)
        }
        for ask in asks.dropLast() {
            _ = try of.of(ask)
        }
        #expect(of.kept(asks[0]) != nil)

        _ = try of.of(asks[Excerpts.kept])

        #expect(Excerpts.kept == 256)
        #expect(of.kept(asks[0]) != nil)
        #expect(of.kept(asks[1]) == nil)
        #expect(of.kept(asks[Excerpts.kept]) != nil)
    }
}
