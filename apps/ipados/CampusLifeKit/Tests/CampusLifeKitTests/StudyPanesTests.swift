import Testing

@testable import CampusLifeKit

/// Where the detail puts the document and the screen, by its width, the size of the text and where the document stands
/// (#178 decisions 1 to 4).
struct StudyPanesTests {
    private static func place(_ x: Double, _ width: Double, _ isShown: Bool = true) -> StudyPanes.Place {
        StudyPanes.Place(x: x, width: width, isShown: isShown)
    }

    @Test func withoutADocumentTheScreenHasTheWholeDetail() {
        for (width, largeText) in [(400.0, false), (760, false), (1376, false), (1376, true)] {
            let panes = StudyPanes.of(width: width, largeText: largeText, document: nil)
            #expect(panes.screen == Self.place(0, width))
            #expect(!panes.document.isShown)
            #expect(!panes.isSplit)
        }
    }

    /// The document first, then the screen (decision 2).
    @Test func from760PointsTheDocumentStandsBeforeTheScreen() {
        let narrow = StudyPanes.of(width: 759, largeText: false, document: .beside)
        #expect(narrow.document == Self.place(0, 759))
        #expect(!narrow.screen.isShown && !narrow.isSplit)

        let wide = StudyPanes.of(width: 760, largeText: false, document: .beside)
        #expect(wide.document == Self.place(0, 420))
        #expect(wide.screen == Self.place(420, 340))
        #expect(wide.isSplit)
        #expect(StudyPanes.order == [.document, .screen])
    }

    @Test func atTheAccessibilitySizesOfTextTwoTake1100Points() {
        let narrow = StudyPanes.of(width: 1099, largeText: true, document: .beside)
        #expect(narrow.document == Self.place(0, 1099) && !narrow.screen.isShown)
        let wide = StudyPanes.of(width: 1100, largeText: true, document: .beside)
        #expect(wide.document == Self.place(0, 704) && wide.screen == Self.place(704, 396))
    }

    @Test(arguments: [(1056.0, 676.0, 380.0), (1376, 936, 440)])
    func whatIsLeftGoesToTheDocument(width: Double, document: Double, screen: Double) {
        let panes = StudyPanes.of(width: width, largeText: false, document: .beside)
        #expect(panes.document.width == document && panes.screen.width == screen)
    }

    @Test func noWidthLeavesAGapOrAPaneTooNarrow() {
        for width in stride(from: 760.0, through: 2000, by: 0.5) {
            let panes = StudyPanes.of(width: width, largeText: false, document: .behind)
            #expect(panes.document.width >= 420 && (340...440).contains(panes.screen.width))
            #expect(panes.document.x == 0 && panes.screen.x == panes.document.width)
            #expect(panes.document.width + panes.screen.width == width)
        }
    }

    @Test func aDocumentBehindIsBehindOnlyWhereThereIsRoomForOne() {
        let one = StudyPanes.of(width: 700, largeText: false, document: .behind)
        #expect(one.screen == Self.place(0, 700) && !one.document.isShown)
        #expect(StudyPanes.of(width: 800, largeText: false, document: .behind).isSplit)
    }

    /// "문서만 보기" (decision 4). fitsTwo tells the way back to both apart from the way back to the screen.
    @Test func aloneTheDocumentHasTheWholeDetail() {
        let wide = StudyPanes.of(width: 1056, largeText: false, document: .alone)
        #expect(wide.document == Self.place(0, 1056) && !wide.screen.isShown)
        #expect(wide.fitsTwo && !wide.isSplit)
        let narrow = StudyPanes.of(width: 700, largeText: false, document: .alone)
        #expect(narrow.document == Self.place(0, 700) && !narrow.fitsTwo)
    }

    /// A pane laid out at no width loses what it is at, as PDFKit its page.
    @Test func aHiddenPaneKeepsAWidth() {
        for width in [0.0, 320, 700, 1056] {
            for document in [nil, StudyPanes.Stand.beside, .behind, .alone] {
                let panes = StudyPanes.of(width: width, largeText: false, document: document)
                #expect(panes.document.width >= 320 && panes.screen.width >= 320, "\(width) \(String(describing: document))")
            }
        }
    }

    /// Going alone and back does not lay the screen out anew.
    @Test func theScreenKeepsItsPlaceWhileTheDocumentIsAlone() {
        let (alone, both) = (StudyPanes.of(width: 1056, largeText: false, document: .alone), StudyPanes.of(width: 1056, largeText: false, document: .beside))
        #expect(alone.screen.x == both.screen.x && alone.screen.width == both.screen.width)
    }
}
