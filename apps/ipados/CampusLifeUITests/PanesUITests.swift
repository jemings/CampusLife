import XCTest

/// The two panes of a window (#178): the document beside the screen, before it and behind it, and the sidebar of a compact
/// window.
///
/// CI runs this class in the simulator job of StudyUITests (ipados.yml).
final class PanesUITests: UITestCase {
    /// #178 decisions 4 and 8: the document has the whole detail when the user wants it, and beside a screen they typed in the
    /// pen takes the input back, on the page it is on.
    func testTheDocumentIsWrittenOnBesideTheScreenTypedInAndIsSeenAlone() {
        let app = launch("seeded")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        expect(app, note, "the note is not on the list")
        note.tap()
        let evidence = element(app, "note.evidence.1.0")
        expect(app, evidence, "the note shows no evidence")
        evidence.tap()
        let alone = button(app, "panes.alone"), both = button(app, "panes.both")
        expect(app, alone, "the document cannot be seen alone")
        alone.tap()
        expect(app, both, "nothing leads back to both")
        XCTAssertTrue(behind(note), "the notes are still there")
        XCTAssertTrue(gone(app.navigationBars["노트"]), "the bar of the notes is still there")
        // The system's button for it is in the bar that went.
        app.buttons["Hide Sidebar"].firstMatch.tap()
        let sidebar = button(app, "panes.sidebar")
        expect(app, sidebar, "nothing opens the sidebar")
        sidebar.tap()
        expect(app, app.staticTexts.matching(identifier: "sidebar.link").firstMatch, "the sidebar did not open")
        both.tap()
        expect(app, note, "the notes do not come back")

        button(app, "ink.write").tap()
        expect(app, element(app, "Drawing-Palette"), "the writing tools did not come up")
        open(app, section: "link")
        let field = app.textFields.matching(identifier: "pairing.url").firstMatch
        expect(app, field, "there is nothing to type in beside the document")
        field.tap()
        XCTAssertTrue(gone(element(app, "Drawing-Palette")), "the tools are up while something is typed")
        field.typeText("https://hub")
        touch(app, CGVector(dx: 0.5, dy: 0.25))
        expect(app, element(app, "Drawing-Palette"), "the page did not take the input back")
        for y in [0.2, 0.3] { draw(app, from: CGVector(dx: 0.3, dy: y), to: CGVector(dx: 0.7, dy: y)) }

        XCTAssertEqual(element(app, "pdf-page").label, "2 / 3쪽")
        button(app, "ink.stop").tap()
        let took = element(app, "uitest.took")
        XCTAssertTrue(eventually { took.exists && took.label.hasPrefix("p2 2 ") }, "the Hub took \(took.exists ? took.label : "nothing")")
    }

    /// #178 decision 4: at the largest text there is room for one pane. The document comes to the front, a screen chosen in the
    /// sidebar comes before it, and "문서로" leads back to its page.
    func testWithRoomForOnePaneTheDocumentAndTheScreenComeToTheFrontInTurn() {
        let app = launchCards(textSize: "UICTContentSizeCategoryAccessibilityXXXL")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        expect(app, note, "the note is not on the list")
        note.tap()
        let evidence = reveal(app, element(app, "note.evidence.1.0"))
        expect(app, evidence, "the note shows no evidence")
        evidence.tap()
        let page = element(app, "pdf-page"), new = app.buttons["새 노트"].firstMatch
        expect(app, page, "the document did not come to the front")
        XCTAssertTrue(gone(new) && behind(note), "the notes are before the document")
        button(app, "panes.screen").tap()
        expect(app, new, "the notes did not come back")
        XCTAssertTrue(behind(page), "the document is before the notes")

        button(app, "panes.document").tap()
        expect(app, page, "nothing leads back to the document")
        open(app, section: "agenda")
        XCTAssertTrue(behind(page), "the screen chosen did not come to the front")
        button(app, "panes.document").tap()
        expect(app, page, "the document was closed")
        XCTAssertEqual(page.label, "2 / 3쪽")
    }

    /// #178 decisions 4 and 6: a reminder tapped while a document is open takes the screen beside it elsewhere, and the document
    /// stays at its page, written on.
    func testAReminderTappedOverADocumentLeavesItOpenAtItsPage() {
        let app = launch(later: "tap")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        expect(app, note, "the note is not on the list")
        note.tap()
        let evidence = element(app, "note.evidence.1.0")
        expect(app, evidence, "the note shows no evidence")
        evidence.tap()
        let page = element(app, "pdf-page"), write = button(app, "ink.write")
        expect(app, write, "there is no way to write on the page")
        write.tap()
        button(app, "ink.next").tap()
        XCTAssertTrue(eventually { page.label == "3 / 3쪽" }, "the page did not turn")

        comes()

        let item = element(app, "item.title")
        expect(app, item, "the reminder does nothing over a document")
        XCTAssertTrue(item.isHittable, "the document is over the Item")
        expect(app, page, "the document was closed")
        XCTAssertEqual(page.label, "3 / 3쪽")
        XCTAssertTrue(button(app, "ink.stop").exists, "the page beside the Item is no longer written on")
    }

    /// #178 decision 4: with room for one pane, a screen chosen in the sidebar while the document is before the one left takes
    /// the touches.
    func testAScreenChosenOverTheDocumentTakesTouches() {
        let app = launchCards(textSize: "UICTContentSizeCategoryAccessibilityXXXL")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        expect(app, note, "the note is not on the list")
        note.tap()
        let evidence = reveal(app, element(app, "note.evidence.1.0"))
        expect(app, evidence, "the note shows no evidence")
        evidence.tap()
        expect(app, element(app, "pdf-page"), "the document did not come to the front")

        openTask(app)

        button(app, "panes.document").tap()
        open(app, section: "lectures")
        let session = showing(app, "3주차 트리 순회")
        expect(app, session, "no lecture")
        session.tap()
        XCTAssertTrue(gone(app.navigationBars["강의"]), "the lectures take no touch")
    }

    /// #178: in a compact window the bar leads back to the sidebar, and a row there, the one just left too, to its screen.
    func testARowOfACompactWindowLeadsToItsScreenAlsoOnceLeft() {
        let app = launch(later: "compact")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트"), back = button(app, "BackButton")
        expect(app, note, "the note is not on the list")

        comes()

        for step in ["as the window becomes narrow", "from the row left"] {
            expect(app, back, "\(step): nothing leads back")
            back.tap()
            open(app, section: "notes")
            expect(app, app.navigationBars["노트"], "\(step): the notes do not come back")
            expect(app, note, "\(step): the notes are empty")
        }
        back.tap()
        open(app, section: "inbox")
        expect(app, element(app, "inbox.accept"), "another row leads nowhere")
        XCTAssertTrue(app.navigationBars["Inbox"].exists)
    }
}
