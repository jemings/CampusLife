import UIKit
import Vision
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
        let alone = button(app, "panes.alone"), both = button(app, "panes.both"), editor = element(app, "note.title")
        expect(app, alone, "the document cannot be seen alone")
        alone.tap()
        expect(app, both, "nothing leads back to both")
        XCTAssertTrue(behind(editor), "the note is still there")
        XCTAssertTrue(gone(app.navigationBars["가져온 트리 노트"]), "the bar of the note is still there")
        // The system's button for it is in the bar that went.
        app.buttons["Hide Sidebar"].firstMatch.tap()
        let sidebar = button(app, "panes.sidebar")
        expect(app, sidebar, "nothing opens the sidebar")
        sidebar.tap()
        expect(app, app.staticTexts.matching(identifier: "sidebar.link").firstMatch, "the sidebar did not open")
        both.tap()
        expect(app, editor, "the note does not come back")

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
        let page = element(app, "pdf-page"), editor = app.navigationBars["가져온 트리 노트"]
        expect(app, page, "the document did not come to the front")
        XCTAssertTrue(gone(editor) && behind(evidence), "the note is before the document")
        button(app, "panes.screen").tap()
        expect(app, editor, "the note did not come back")
        XCTAssertTrue(behind(page), "the document is before the note")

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

    /// #178 decision 9: a note is written beside the document it cites. Pressing its evidence takes nothing away, the page is
    /// turned and written on, and the note is typed on and saved.
    func testANoteIsWrittenBesideTheDocumentItCites() {
        let app = launch("seeded")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        expect(app, note, "the note is not on the list")
        note.tap()
        let title = element(app, "note.title"), save = button(app, "note.save")
        expect(app, title, "the note does not open")
        title.tap()
        let typed = type(" one", in: title)

        reveal(app, element(app, "note.evidence.1.0")).tap()
        let page = element(app, "pdf-page"), write = button(app, "ink.write")
        expect(app, write, "the evidence opened no PDF")
        XCTAssertEqual(page.label, "2 / 3쪽")
        XCTAssertEqual(title.value as? String, typed, "the evidence took the text")
        XCTAssertTrue(app.keyboards.firstMatch.exists, "the evidence took the input from the title")
        write.tap()
        draw(app, from: CGVector(dx: 0.3, dy: 0.2), to: CGVector(dx: 0.7, dy: 0.2))
        button(app, "ink.next").tap()
        XCTAssertTrue(eventually { page.label == "3 / 3쪽" }, "the page did not turn")

        let body = element(app, "note.body"), lines = (1...12).map { "\nline \($0)" }.joined() + "\nbanana"
        body.tap()
        XCTAssertTrue(gone(element(app, "Drawing-Palette")), "the tools are up while the note is typed")
        let written = type(lines, in: body)
        XCTAssertTrue(save.isHittable, "the save is not in reach while the note is typed")
        XCTAssertTrue(eventually(within: 5) { reads(app, "banana", above: app.keyboards.firstMatch) }, "the line typed is under the keyboard")
        touch(app, CGVector(dx: 0.5, dy: 0.25))
        draw(app, from: CGVector(dx: 0.3, dy: 0.3), to: CGVector(dx: 0.7, dy: 0.3))
        for turned in [UIDeviceOrientation.portrait, .landscapeLeft] {
            XCUIDevice.shared.orientation = turned
            XCTAssertTrue(eventually { (app.frame.height > app.frame.width) == (turned == .portrait) })
            XCTAssertTrue(eventually { page.label == "3 / 3쪽" }, "turning the iPad turned the page")
        }
        XCTAssertTrue(eventually { title.isHittable && title.value as? String == typed && body.value as? String == written }, "turning the iPad took the text")

        save.tap()
        XCTAssertTrue(gone(title), "the note saved does not close")
        expect(app, showing(app, "line 1"), "the list does not show what was saved")
        XCTAssertTrue(page.exists, "the save closed the document")
        button(app, "ink.stop").tap()
        let took = element(app, "uitest.took")
        XCTAssertTrue(eventually { took.exists && took.label.contains("p3 1 ") }, "the Hub took \(took.exists ? took.label : "nothing")")
    }

    /// #178 decision 9: what is typed in a note is there after another screen, and goes only once the user says so: at "닫기"
    /// and at another note. In a compact window the swipe from the edge leads to the sidebar and takes nothing.
    func testWhatIsTypedInANoteStaysUntilTheUserLetsItGo() {
        let app = launch(later: "compact")
        let title = openNote(app), close = button(app, "note.close"), discard = showing(app, "저장 안 함")
        title.tap()
        let typed = type(" 2", in: title)

        open(app, section: "inbox")
        expect(app, element(app, "inbox.accept"), "the Inbox does not open")
        XCTAssertFalse(discard.exists, "leaving the screen asks, though nothing goes")
        open(app, section: "notes")
        expect(app, title, "the note is not as it was left")
        XCTAssertEqual(title.value as? String, typed, "another screen took the text")
        close.tap()
        expect(app, discard, "the editor does not ask")
        element(app, "PopoverDismissRegion").tap()
        XCTAssertTrue(gone(discard))
        XCTAssertEqual(title.value as? String, typed, "the question took the text")

        openLecture(app)
        reveal(app, showing(app, "가져온 트리 노트")).tap()
        expect(app, discard, "another note takes the place of the one typed in without a word")
        discard.tap()
        XCTAssertTrue(eventually { title.exists && title.value as? String == "가져온 트리 노트" }, "the other note does not open")

        title.tap()
        let other = type(" 3", in: title)
        comes()
        expect(app, button(app, "BackButton"), "nothing leads to the sidebar")
        let edge = app.coordinate(withNormalizedOffset: CGVector(dx: 0.001, dy: 0.5))
        edge.press(forDuration: 0.05, thenDragTo: edge.withOffset(CGVector(dx: 1100, dy: 0)), withVelocity: .fast, thenHoldForDuration: 0.5)
        open(app, section: "notes")
        expect(app, title, "the note is not as it was left by a swipe")
        XCTAssertEqual(title.value as? String, other, "a swipe from the edge took the text")
        close.tap()
        expect(app, discard, "the editor does not ask")
        discard.tap()
        expect(app, app.navigationBars["노트"], "the list does not come back")
    }

    /// What field holds once text is typed in it.
    private func type(_ text: String, in field: XCUIElement) -> String {
        field.typeText(text)
        XCTAssertTrue(eventually { (field.value as? String)?.contains(text) == true }, "not all that was typed is there: \(field.value ?? "")")
        return field.value as? String ?? ""
    }

    /// Whether text is read on the screen above element.
    private func reads(_ app: XCUIApplication, _ text: String, above element: XCUIElement) -> Bool {
        // The whole screen: the picture of an app that is turned is cut off.
        let picture = XCUIScreen.main.screenshot().image, part = element.exists ? element.frame.minY / app.frame.height : 1
        guard let screen = UIGraphicsImageRenderer(size: picture.size).image(actions: { _ in picture.draw(at: .zero) }).cgImage else { return false }
        let reading = VNRecognizeTextRequest()
        reading.regionOfInterest = CGRect(x: 0, y: 1 - part, width: 1, height: part)
        try? VNImageRequestHandler(cgImage: screen).perform([reading])
        return (reading.results ?? []).contains { $0.topCandidates(1).first?.string.contains(text) == true }
    }
}
