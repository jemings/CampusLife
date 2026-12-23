import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The page conversion and the file of strokes.v1, over the contract's shared pages (HARNESS "strokes.v1의 좌표와 점").
struct StrokesFileTests {
    struct Page: Sendable, CustomTestStringConvertible {
        let fixture: String
        let media: PageSpace.Box
        let crop: PageSpace.Box?
        let rotate: Int64
        /// Where the fixture's stroke goes, in PDF user space.
        let marks: [PageSpace.Point]

        var testDescription: String { fixture }
    }

    static let paper = PageSpace.Box(0, 0, 600, 800), cropped = PageSpace.Box(50, 100, 550, 700)
    static let marks = [(100.0, 550.0), (300, 400), (25, 730)].map { PageSpace.Point(x: $0, y: $1) }

    /// The pages of packages/api-contracts/tests/test_strokes.py PAGES.
    static let pages = [0, 90, 180, 270].map {
        Page(fixture: "cropped_page_turned_\($0)", media: paper, crop: cropped, rotate: $0, marks: marks)
    } + [
        Page(fixture: "page_turned_by_minus_90", media: paper, crop: cropped, rotate: -90, marks: marks),
        Page(
            fixture: "page_whose_crop_box_passes_its_media_box", media: paper, crop: PageSpace.Box(-50, -50, 650, 850), rotate: 0,
            marks: [(150.0, 600.0), (300, 400), (630, 400)].map { PageSpace.Point(x: $0, y: $1) }
        ),
        Page(
            fixture: "page_without_a_crop_box", media: PageSpace.Box(10, 20, 610, 820), crop: nil, rotate: 0,
            marks: [(160.0, 620.0), (310, 420), (-20, 20)].map { PageSpace.Point(x: $0, y: $1) }
        ),
    ]

    @Test(arguments: pages) func aPageHoldsItsMarksWhereItDisplaysThem(page: Page) throws {
        let file = try WireJSON.decode(Strokes.self, from: Self.fixture("valid/annotation_layer/strokes/\(page.fixture).json"))
        let space = try #require(PageSpace(mediaBox: page.media, cropBox: page.crop, rotate: page.rotate))

        #expect(space.pageBox == file.pageBox)
        let places = file.strokes[0].points.map { PageSpace.Point(x: $0.x, y: $0.y) }
        #expect(places.count == page.marks.count)
        for (mark, place) in zip(page.marks, places) {
            #expect(near(space.displayed(mark), place, 1e-9), "\(mark)")
            #expect(near(space.userSpace(place), mark, 1e-6), "\(place)")
        }
    }

    @Test func theCornersOfABoxCountInEitherOrder() throws {
        let turned = PageSpace.Box(550, 700, 50, 100)
        #expect(turned == Self.cropped)
        #expect(PageSpace(mediaBox: Self.paper, cropBox: turned, rotate: 450) == PageSpace(mediaBox: Self.paper, cropBox: Self.cropped, rotate: 90))
    }

    @Test func aPageThatShowsNothingIsNotWrittenOn() {
        #expect(PageSpace(mediaBox: Self.paper, cropBox: PageSpace.Box(700, 0, 900, 800), rotate: 0) == nil)
        #expect(PageSpace(mediaBox: Self.paper, cropBox: PageSpace.Box(600, 0, 900, 800), rotate: 0) == nil)
        #expect(PageSpace(mediaBox: PageSpace.Box(0, 0, 0, 0), cropBox: nil, rotate: 0) == nil)
        #expect(PageSpace(mediaBox: Self.paper, cropBox: nil, rotate: 45) == nil)
        #expect(PageSpace(mediaBox: PageSpace.Box(0, 0, .infinity, 1), cropBox: nil, rotate: 0) == nil)
    }

    @Test func whatIsWrittenIsInsideTheBounds() throws {
        let points = [
            StrokePoint(x: 0.123456789, y: -0.000004), StrokePoint(x: 1e9, y: -1e9, width: 0, opacity: 1.5),
            StrokePoint(x: 0, y: 0, width: 1e9, opacity: -1),
        ]
        let strokes = Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: [
            Stroke(ink: .marker, color: "#ff000080", width: -3, points: points),
            Stroke(ink: .pen, color: "#000000ff", width: 1, points: []),
        ])
        let written = try WireJSON.decode(Strokes.self, from: strokes.written())
        #expect(written.v == 1 && written.strokes.count == 1)
        #expect(written.strokes[0].width == 0.001)
        #expect(written.strokes[0].points == [
            StrokePoint(x: 0.12346, y: 0), StrokePoint(x: 100, y: -100, width: 0.001, opacity: 1),
            StrokePoint(x: 0, y: 0, width: 1_000_000, opacity: 0),
        ])
    }

    @Test func aNumberThatIsNoneIsNotWritten() {
        for point in [StrokePoint(x: .nan, y: 0), StrokePoint(x: 0, y: .infinity), StrokePoint(x: 0, y: 0, opacity: .nan)] {
            let strokes = Strokes(pageBox: PageBox(w: 1, h: 1, rotation: 0), strokes: [Stroke(ink: .pen, color: "#000000ff", width: 1, points: [point])])
            #expect(throws: StoreError.self) { try strokes.written() }
        }
    }

    @Test func aPageOfMoreThanAHubReadsIsNotWritten() {
        let points = Array(repeating: StrokePoint(x: 0.12345, y: 0.12345, width: 1.234567890123, opacity: 0.123456789012), count: 500_000)
        let strokes = Strokes(pageBox: PageBox(w: 1, h: 1, rotation: 0), strokes: [Stroke(ink: .pen, color: "#000000ff", width: 1, points: points)])
        #expect(throws: Strokes.TooLarge.self) { try strokes.written() }
    }

    @Test func theFilesOfTheContractAreWhollyKnownAndThoseOfANewerAppAreNot() throws {
        for page in Self.pages {
            #expect(Strokes.isWhollyKnown(try Self.fixture("valid/annotation_layer/strokes/\(page.fixture).json")), "\(page.fixture)")
        }
        #expect(!Strokes.isWhollyKnown(try Self.fixture("forward/annotation_layer/strokes/text_notes_in_a_newer_version.json")))
        for member in [#""more":1,"#, ""] {
            let file = ##"{"v":1,"page_box":{"w":1.0,"h":1,"rotation":0},"strokes":[{"ink":"pen","color":"#000000ff","width":1,"points":[{\##(member)"x":0,"y":0}]}]}"##
            #expect(Strokes.isWhollyKnown(Data(file.utf8)) == member.isEmpty)
        }
        #expect(!Strokes.isWhollyKnown(Data("[]".utf8)))
    }

    private func near(_ one: PageSpace.Point, _ other: PageSpace.Point, _ by: Double) -> Bool {
        abs(one.x - other.x) <= by && abs(one.y - other.y) <= by
    }

    /// A file of packages/api-contracts/fixtures.
    private static func fixture(_ path: String) throws -> Data {
        var root = URL(filePath: #filePath)
        for _ in 0..<6 { root.deleteLastPathComponent() }
        return try Data(contentsOf: root.appending(path: "packages/api-contracts/fixtures/\(path)"))
    }
}
