import UIKit
import XCTest

/// Walks through the app against UITestHub, the Debug build's Hub inside the app (#16 PR8 decision 8): pairing with a
/// typed code, a course's PDF opened at its page, a conflict resolved by taking the value it kept, the alarm screen
/// saying alarms cannot ring before permission is asked, a Suggestion accepted from the Inbox, the accept editor and
/// evidence of one, the Inbox row's badge, a date picked in the editor, a refused card decided again, an excerpt
/// asked again, two pages written on, a page scrolled to and written on, a file imported into a lecture and sent, pasted text the Hub refused discarded from its row once the user
/// says yes, a file and a link whose target comes back while that is asked, a link refused anew while that is asked, a link
/// dropped from its sheet, the original of a sent file freed after its warning, what a tapped reminder and a file opened here
/// do to typed text, a check that fails while the user is elsewhere, an accept that fails once its editor has closed, and a
/// title whose record another device classified; and cards reviewed to the end, and left for their evidence and come back to.
final class CampusLifeUITests: XCTestCase {
    static let wait: TimeInterval = 30

    override func setUp() {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .landscapeLeft
    }

    /// The app against UITestHub's scenario, with the trouble its Hub makes if any.
    func launch(_ scenario: String, trouble: String? = nil) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", scenario] + (trouble.map { ["-UITestHubTrouble", $0] } ?? [])
        app.launch()
        return app
    }

    /// The count the sidebar row of section shows as its badge; a row without one shows 0.
    func badge(_ app: XCUIApplication, _ section: String) -> Int {
        let row = app.staticTexts.matching(identifier: "sidebar.\(section)").firstMatch
        return (row.value as? String).flatMap { Int($0) } ?? 0
    }

    /// Asks check until it holds or timeout passes.
    func eventually(within timeout: TimeInterval = CampusLifeUITests.wait, _ check: () -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if check() { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        }
        return check()
    }

    func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// The button itself: one in a bar sits in an element of the same identifier, which counts as enabled whatever it is.
    func button(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.buttons.matching(identifier: identifier).firstMatch
    }

    /// The "버리기" that answers a question, not the one of the row that asked it.
    func dropping(_ app: XCUIApplication, besides asked: String) -> XCUIElement {
        answering(app, "버리기", besides: [asked])
    }

    /// The button that answers a question, not those of the same label that ask it.
    func answering(_ app: XCUIApplication, _ label: String, besides asked: [String]) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label == %@ AND NOT identifier IN %@", label, asked)).firstMatch
    }

    /// Whatever shows text: a row's button carries the texts of its label, so a text is looked for in labels.
    func showing(_ app: XCUIApplication, _ text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
    }

    /// Whether element is gone, or goes in time: what closes, as a sheet does, is still there for a moment.
    func gone(_ element: XCUIElement) -> Bool {
        eventually { !element.exists }
    }

    /// A sidebar row: its label's text, as the identifier reaches the label's icon too and the icon takes no tap.
    func open(_ app: XCUIApplication, section: String) {
        let row = app.staticTexts.matching(identifier: "sidebar.\(section)").firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no sidebar row \(section)")
        row.tap()
    }

    func testPairingWithTheAddressAndTheTypedCode() {
        let app = launch("pairing")
        open(app, section: "link")
        XCTAssertTrue(showing(app, "아직 연결된 Hub가 없습니다.").waitForExistence(timeout: Self.wait))

        let address = element(app, "pairing.url")
        address.tap()
        address.typeText("fake-hub.invalid")
        let code = element(app, "pairing.code")
        code.tap()
        code.typeText("0000-0000-0000-0000-0000-0000-0000-0000")
        element(app, "pairing.connect").tap()

        XCTAssertTrue(showing(app, "https://fake-hub.invalid").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(gone(showing(app, "아직 연결된 Hub가 없습니다.")))
        // Used, they are typed no more: a reminder tapped from here on has nothing to wait for.
        XCTAssertTrue(eventually { (address.value as? String) != "fake-hub.invalid" }, "the address used is still typed")
    }

    func testACoursesPDFOpensAtItsFirstPage() {
        let app = launch("seeded")
        open(app, section: "materials")
        XCTAssertTrue(showing(app, "자료구조").waitForExistence(timeout: Self.wait))

        let file = showing(app, "트리.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()

        let page = element(app, "pdf-page")
        XCTAssertTrue(page.waitForExistence(timeout: Self.wait))
        XCTAssertEqual(page.label, "1 / 3쪽")
    }

    /// #17: "필기" lays the canvas over the page alone on the screen, a stroke gets to the Hub at the place of the page it
    /// was drawn at, on the page turned to as well, and the page can be written on again.
    func testWhatIsWrittenOnAPageGetsToTheHubWhereItWasDrawn() throws {
        let app = launch("seeded")
        open(app, section: "materials")
        let file = showing(app, "트리.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()
        let write = button(app, "ink.write")
        XCTAssertTrue(write.waitForExistence(timeout: Self.wait), "there is no way to write on the page")
        write.tap()

        draw(app, from: CGVector(dx: 0.3, dy: 0.2), to: CGVector(dx: 0.7, dy: 0.2))
        button(app, "ink.next").tap()
        if !eventually({ self.element(app, "pdf-page").label == "2 / 3쪽" }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the page did not turn: \(element(app, "pdf-page").label)")
        }
        draw(app, from: CGVector(dx: 0.2, dy: 0.15), to: CGVector(dx: 0.2, dy: 0.35))
        button(app, "ink.stop").tap()
        XCTAssertTrue(write.waitForExistence(timeout: Self.wait), "the page is still written on")
        XCTAssertFalse(element(app, "ink.unsaved").exists)
        app.buttons["닫기"].firstMatch.tap()

        let took = element(app, "uitest.took")
        XCTAssertTrue(eventually { took.exists && took.label.contains("p1") && took.label.contains("p2") }, "the Hub took \(took.exists ? took.label : "nothing")")
        let pages = took.label.split(separator: ";").map { $0.split(separator: " ").dropFirst().compactMap { Double($0) } }
        for (page, expected) in zip(pages, [[1, 0.3, 0.2, 0.7, 0.2], [1, 0.2, 0.15, 0.2, 0.35]]) {
            XCTAssertEqual(page.count, 5, took.label)
            for (value, wanted) in zip(page, expected) { XCTAssertEqual(value, wanted, accuracy: 0.03, took.label) }
        }
    }

    /// #17 PR6b: another device's handwriting and this iPad's conflict on a page. One goes once both were shown and the
    /// user said yes, and the pen then goes on in the other device's, which is copied with its stroke.
    func testTheUserKeepsOneOfTwoInksAndGoesOnInTheOtherDevices() throws {
        let app = launch("seeded", trouble: "two-inks")
        open(app, section: "materials")
        let file = showing(app, "트리.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()
        let matters = button(app, "ink.matters")
        XCTAssertTrue(matters.waitForExistence(timeout: Self.wait), "nothing leads to the handwriting of the page")
        matters.tap()

        let keep = button(app, "matters.keep.original")
        XCTAssertTrue(eventually { keep.exists && keep.isEnabled }, "both were not shown")
        XCTAssertTrue(showing(app, "다른 기기").exists && showing(app, "이 iPad").exists)
        XCTAssertTrue(showing(app, "Hub가 그린 때").exists)
        keep.tap()
        XCTAssertTrue(showing(app, "모든 기기에서 사라지고, 앱에서 되돌릴 수 없습니다.").waitForExistence(timeout: Self.wait))
        answering(app, "이것만 두기", besides: ["matters.keep.original", "matters.keep.sibling"]).tap()
        XCTAssertTrue(eventually { !keep.exists }, "the two are still asked about")

        button(app, "matters.go-on").tap()
        let yes = answering(app, "이어 쓰기", besides: ["matters.go-on"])
        XCTAssertTrue(yes.waitForExistence(timeout: Self.wait))
        yes.tap()
        // The part of the page on the screen ends above the tools, halfway down.
        draw(app, from: CGVector(dx: 0.3, dy: 0.3), to: CGVector(dx: 0.7, dy: 0.3))
        button(app, "ink.stop").tap()
        app.buttons["닫기"].firstMatch.tap()

        let took = element(app, "uitest.took")
        if !eventually({ took.exists && took.label.hasPrefix("p1 2 ") }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the Hub took \(took.exists ? took.label : "nothing")")
        }
    }

    /// #17 PR7b: this iPad's handwriting on one edition of a PDF is carried to another. The card says what goes and what is
    /// there; once it is accepted this iPad goes on in the copy, with its stroke and one more.
    func testHandwritingIsCarriedToAnotherEditionAndWrittenOnThere() throws {
        let app = launch("seeded", trouble: "carries-ink")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "필기 이월: 옛 판 트리.pdf → 새 판 트리 2판.pdf").waitForExistence(timeout: Self.wait), "no card: \(app.debugDescription)")
        for said in ["옛 판의 필기 1쪽을 새 판의 같은 쪽에 복사합니다.", "그 가운데 1쪽은 새 판에 이미 필기가 있습니다.", "내용이 밀린 것은 알아차리지 못하므로"] {
            XCTAssertTrue(showing(app, said).exists, "the card does not say: \(said)")
        }
        element(app, "inbox.accept").tap()
        XCTAssertTrue(eventually { !self.showing(app, "옛 판의 필기 1쪽").exists }, "the card still waits")

        open(app, section: "materials")
        let file = showing(app, "트리 2판.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()
        let write = button(app, "ink.write")
        XCTAssertTrue(write.waitForExistence(timeout: Self.wait), "there is no way to write on the page")
        write.tap()
        draw(app, from: CGVector(dx: 0.3, dy: 0.3), to: CGVector(dx: 0.7, dy: 0.3))
        button(app, "ink.stop").tap()
        app.buttons["닫기"].firstMatch.tap()

        let took = element(app, "uitest.took")
        if !eventually({ took.exists && took.label.hasPrefix("p1 2 ") }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the Hub took \(took.exists ? took.label : "nothing")")
        }
    }

    /// #17 PR7b: the handwriting comes to a page this iPad had written on, so two layers of its own lie there. The pen goes
    /// on in one, and in the other once the user says so in "이 쪽의 필기".
    func testTheUserPicksWhichOfTheirOwnInksThePenGoesOnIn() throws {
        let app = launch("seeded", trouble: "carries-onto-own")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "필기 이월: 옛 판 트리.pdf → 새 판 트리 2판.pdf").waitForExistence(timeout: Self.wait), "no card: \(app.debugDescription)")
        element(app, "inbox.accept").tap()
        XCTAssertTrue(eventually { !self.showing(app, "옛 판의 필기 1쪽").exists }, "the card still waits")
        open(app, section: "materials")
        let file = showing(app, "트리 2판.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()
        let write = button(app, "ink.write")
        XCTAssertTrue(write.waitForExistence(timeout: Self.wait), "there is no way to write on the page")
        write.tap()
        draw(app, from: CGVector(dx: 0.3, dy: 0.3), to: CGVector(dx: 0.7, dy: 0.3))
        button(app, "ink.stop").tap()
        app.buttons["닫기"].firstMatch.tap()
        let took = element(app, "uitest.took")
        XCTAssertTrue(eventually { took.exists && took.label.hasPrefix("p1 2 ") }, "the Hub took \(took.exists ? took.label : "nothing")")
        let first = took.label

        file.tap()
        let matters = button(app, "ink.matters")
        XCTAssertTrue(matters.waitForExistence(timeout: Self.wait), "nothing leads to the handwriting of the page")
        matters.tap()
        let pick = button(app, "matters.pick")
        XCTAssertTrue(pick.waitForExistence(timeout: Self.wait), "there is no other to go on in")
        XCTAssertTrue(showing(app, "지금 이어 쓰는 필기").exists, "nothing says which the pen goes on in")
        pick.tap()
        draw(app, from: CGVector(dx: 0.3, dy: 0.36), to: CGVector(dx: 0.7, dy: 0.36))
        button(app, "ink.stop").tap()
        app.buttons["닫기"].firstMatch.tap()
        if !eventually({ took.label != first }) || !took.label.hasPrefix("p1 2 ") {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the Hub took \(took.label) after \(first)")
        }
    }

    /// The reader scrolled to another page first: "필기" stays on it, and the stroke is of that page.
    func testWritingStartsOnThePageTheReaderScrolledTo() throws {
        let app = launch("seeded")
        open(app, section: "materials")
        let file = showing(app, "트리.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()
        let page = element(app, "pdf-page")
        XCTAssertTrue(page.waitForExistence(timeout: Self.wait))
        for _ in 0..<10 where page.label == "1 / 3쪽" {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.7))
                .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.35)))
            _ = eventually(within: 2) { page.label != "1 / 3쪽" }
        }
        let shown = page.label
        XCTAssertNotEqual(shown, "1 / 3쪽", "the page did not scroll")

        button(app, "ink.write").tap()
        draw(app, from: CGVector(dx: 0.3, dy: 0.2), to: CGVector(dx: 0.7, dy: 0.2))
        XCTAssertEqual(page.label, shown)
        button(app, "ink.stop").tap()
        app.buttons["닫기"].firstMatch.tap()

        let took = element(app, "uitest.took")
        XCTAssertTrue(eventually { took.exists }, "the Hub took nothing")
        XCTAssertTrue(took.label.hasPrefix("p\(shown.prefix(1)) 1 ") && !took.label.contains(";"), took.label)
        let ends = took.label.split(separator: " ").dropFirst(2).compactMap { Double($0) }
        XCTAssertEqual(ends.count, 4, took.label)
        for (value, wanted) in zip(ends, [0.3, 0.2, 0.7, 0.2]) { XCTAssertEqual(value, wanted, accuracy: 0.03, took.label) }
    }

    /// One stroke of a finger between two places of the page on the screen, counted from its top left. PDFKit tells only of
    /// its own pages, so the canvas is known to be there by its tools, and its place by the page's frame.
    func draw(_ app: XCUIApplication, from: CGVector, to: CGVector) {
        let page = app.textViews.firstMatch.children(matching: .other).firstMatch
        func need(_ element: XCUIElement, _ missing: String) {
            if element.waitForExistence(timeout: Self.wait) { return }
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail(missing)
        }
        need(page, "no page is on the screen")
        need(element(app, "Drawing-Palette"), "the writing tools did not come up")
        let frame = page.frame
        func place(_ at: CGVector) -> XCUICoordinate {
            app.coordinate(withNormalizedOffset: .zero)
                .withOffset(CGVector(dx: frame.minX + at.dx * frame.width, dy: frame.minY + at.dy * frame.height))
        }
        place(from).press(forDuration: 0.1, thenDragTo: place(to))
    }

    /// #16 PR8a review #11: a note's evidence opens the cited page, not the first, through AppServices.open; the note
    /// forked from an earlier AI note says a newer one came (PR8d decision 11).
    func testANotesEvidenceOpensItsPageAndAForkSaysANewerNoteCame() {
        let app = launch("seeded")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        XCTAssertTrue(note.waitForExistence(timeout: Self.wait))
        note.tap()

        XCTAssertTrue(element(app, "note.newer").waitForExistence(timeout: Self.wait), "no 새 버전 있음 banner")
        let evidence = element(app, "note.evidence.1.0")
        XCTAssertTrue(evidence.waitForExistence(timeout: Self.wait))
        evidence.tap()

        let page = element(app, "pdf-page")
        if !page.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the evidence opened no PDF")
        }
        XCTAssertEqual(page.label, "2 / 3쪽")
    }

    /// #16 PR8d, #239 decision 9: 강의 → the session → its AI note, the model's text as written → a citation of the
    /// recording opens it there, silent, beside its transcript, the line there marked; a tap on a line plays from it, and
    /// the mark goes on with what is heard.
    func testALectureNotesEvidencePlaysTheRecordingBesideItsTranscript() {
        let app = launch("seeded")
        open(app, section: "lectures")
        let session = showing(app, "3주차 트리 순회")
        XCTAssertTrue(session.waitForExistence(timeout: Self.wait))
        session.tap()

        XCTAssertTrue(showing(app, "전위 순회는 **뿌리**를 먼저 방문한다.").waitForExistence(timeout: Self.wait), "the note's text is not shown as written")
        XCTAssertTrue(showing(app, "1개 제외").exists, "the note's warning is not shown")
        let evidence = element(app, "lecture.evidence.1.0")
        XCTAssertTrue(evidence.waitForExistence(timeout: Self.wait))
        evidence.tap()

        let first = element(app, "transcript.line.0")
        if !first.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the recording opened without its transcript")
        }
        XCTAssertTrue(element(app, "media-pane").exists, "no player")
        // The citation starts at 0:01, in the second line (0:00.8–0:02); the first (0:00–0:00.8) is what a load at 0 marks.
        let cited = element(app, "transcript.line.1")
        XCTAssertTrue(eventually { cited.value as? String == "지금" }, "the line heard at 0:01 is not marked: \(String(describing: cited.value))")
        XCTAssertNotEqual(first.value as? String, "지금", "the recording opened at its start, not at the citation")

        // Were it playing, the third line (from 0:02) would be marked by now.
        let third = element(app, "transcript.line.2")
        XCTAssertFalse(eventually(within: 4) { cited.value as? String != "지금" }, "the recording played as it opened")

        third.tap()
        XCTAssertTrue(eventually { third.value as? String == "지금" }, "a tap on a line did not go to it")
        XCTAssertNotEqual(cited.value as? String, "지금")
        first.tap()
        XCTAssertTrue(eventually { third.value as? String != "지금" }, "a tap on the first line did not go to it")
        XCTAssertTrue(eventually { third.value as? String == "지금" }, "a tap on the first line did not play on to the third")
    }

    /// Opens 강의, its session, and waits for the session's AI note.
    func openLecture(_ app: XCUIApplication) {
        open(app, section: "lectures")
        let session = showing(app, "3주차 트리 순회")
        XCTAssertTrue(session.waitForExistence(timeout: Self.wait))
        session.tap()
        XCTAssertTrue(showing(app, "전위 순회는 **뿌리**를 먼저 방문한다.").waitForExistence(timeout: Self.wait), "the session's note did not open")
    }

    /// element once it is on screen, scrolling the list up for it at most four times.
    func reveal(_ app: XCUIApplication, _ element: XCUIElement) -> XCUIElement {
        for _ in 0..<4 where !(element.exists && element.isHittable) {
            app.swipeUp()
        }
        return element
    }

    /// #16 PR8d decision 5 (review row 2): a photo's evidence draws the photo, not a PDF it is not.
    func testALecturePhotosEvidenceShowsThePicture() {
        let app = launch("seeded")
        openLecture(app)

        let evidence = reveal(app, element(app, "lecture.evidence.3.0"))
        XCTAssertTrue(evidence.waitForExistence(timeout: Self.wait))
        evidence.tap()

        if !element(app, "picture-pane").waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the photo did not open as a picture")
        }
    }

    /// #16 PR8d decisions 3 and 9 (review row 3): the session whose next note the Hub is making says so beside the
    /// note, and a block without evidence says "근거 없음".
    func testALectureDetailSaysANewNoteIsBeingMadeAndABlockWithoutEvidence() {
        let app = launch("seeded")
        openLecture(app)

        XCTAssertTrue(element(app, "lecture.making").waitForExistence(timeout: Self.wait), "no 새 노트를 만드는 중")
        XCTAssertTrue(showing(app, "근거 없음").exists, "the heading without refs does not say 근거 없음")
    }

    /// #16 PR8d decision 7 (review row 3): a recording of the session plays beside its transcript.
    func testALecturesRecordingPlaysBesideItsTranscript() {
        let app = launch("seeded")
        openLecture(app)

        let recording = reveal(app, element(app, "lecture.recording.0"))
        XCTAssertTrue(recording.waitForExistence(timeout: Self.wait))
        recording.tap()

        if !element(app, "transcript.line.0").waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the recording did not open beside its transcript")
        }
    }

    /// #16 PR8d decision 11 (review row 3): a note forked from the session's note opens in the 8a editor.
    func testALecturesForkedNoteOpensInTheEditor() {
        let app = launch("seeded")
        openLecture(app)

        let fork = reveal(app, showing(app, "가져온 트리 노트"))
        XCTAssertTrue(fork.waitForExistence(timeout: Self.wait))
        fork.tap()

        let title = element(app, "note.title")
        XCTAssertTrue(title.waitForExistence(timeout: Self.wait), "the forked note did not open in the editor")
        XCTAssertEqual(title.value as? String, "가져온 트리 노트")
    }

    /// #16 PR8d decision 11 (review row 3): a note forked from the current AI note has no "새 버전 있음", and its
    /// link opens the session's 강의 상세.
    func testAForkOfTheCurrentNoteSaysNoNewerOneAndOpensItsLecture() {
        let app = launch("seeded")
        open(app, section: "notes")
        let note = showing(app, "현재 노트 정리")
        XCTAssertTrue(note.waitForExistence(timeout: Self.wait))
        note.tap()

        let lecture = element(app, "note.lecture")
        XCTAssertTrue(lecture.waitForExistence(timeout: Self.wait), "no 강의 상세 link")
        XCTAssertFalse(element(app, "note.newer").exists, "a fork of the current note says a newer one came")
        lecture.tap()

        XCTAssertTrue(showing(app, "전위 순회는 **뿌리**를 먼저 방문한다.").waitForExistence(timeout: Self.wait), "the link did not open 강의 상세")
    }

    /// #16 PR6 P8: "비싼 망에서도 큰 파일 보내기" is the user's and stays as set across launches.
    func testTheLargeFileSettingStaysAsSetAcrossLaunches() {
        var app = launch("seeded")
        open(app, section: "sync")
        var toggle = app.switches["sync.large"]
        XCTAssertTrue(toggle.waitForExistence(timeout: Self.wait), "no large-file setting")
        let before = toggle.value as? String
        toggle.switches.firstMatch.tap()
        XCTAssertNotEqual(toggle.value as? String, before, "the setting did not change")

        app.terminate()
        app = launch("seeded")
        open(app, section: "sync")
        toggle = app.switches["sync.large"]
        XCTAssertTrue(toggle.waitForExistence(timeout: Self.wait))
        if toggle.value as? String == before {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the setting went back across a launch")
        }
        toggle.switches.firstMatch.tap()
        XCTAssertEqual(toggle.value as? String, before)
    }

    func testTakingTheKeptValueResolvesTheConflict() {
        let app = launch("seeded")
        open(app, section: "conflicts")
        let record = showing(app, "트리 정리")
        XCTAssertTrue(record.waitForExistence(timeout: Self.wait))
        record.tap()

        let take = app.buttons["채택"]
        XCTAssertTrue(take.waitForExistence(timeout: Self.wait))
        take.tap()
        element(app, "conflict.resolve").tap()

        XCTAssertTrue(showing(app, "열린 충돌이 없습니다.").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(gone(showing(app, "트리 정리")))
        open(app, section: "notes")
        // The kept value reaches the notes list only once the Hub took the resolve and a pull brought the note back.
        let body = showing(app, "트리는 계층을 이루는 비선형 구조다.")
        if !body.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the notes list does not show the kept value")
        }
    }

    func testAcceptingASuggestionFromTheInboxMakesItsItem() {
        let app = launch("seeded")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "새 항목: 트리 순회 정리").waitForExistence(timeout: Self.wait), "no card: \(app.debugDescription)")

        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait), "no accept: \(app.debugDescription)")
        accept.tap()

        XCTAssertTrue(showing(app, "수락함: 트리 순회 정리").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(gone(element(app, "inbox.accept")))
    }

    /// #176 PR1: a check on the list, the Item opened from its row, and an accepted card's way to the Item it made.
    func testACheckedTaskOpensItsItemAndAnAcceptedCardLeadsToItsItem() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubNow", "2026-03-05T00:00:00.000Z"]
        app.launch()
        open(app, section: "agenda")
        XCTAssertTrue(showing(app, "마감 · 2026-03-05 10:00").waitForExistence(timeout: Self.wait), "the task is not on the list")

        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        check.tap()
        XCTAssertTrue(eventually { check.isSelected }, "the task does not show checked")
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch.tap()
        expect(app, button(app, "item.progress"), "the Item does not open")
        expectProgress(app, "끝냄")

        open(app, section: "inbox")
        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait))
        accept.tap()
        let made = element(app, "inbox.item")
        XCTAssertTrue(made.waitForExistence(timeout: Self.wait), "the accepted card leads nowhere")
        made.tap()
        let title = element(app, "item.title")
        XCTAssertTrue(title.waitForExistence(timeout: Self.wait), "the made Item does not open")
        XCTAssertTrue(eventually { title.label.contains("트리 순회 정리") }, title.label)
    }

    /// The picker of the progress shows name, on the button itself or on a text in it.
    func expectProgress(_ app: XCUIApplication, _ name: String) {
        let picker = app.descendants(matching: .any).matching(identifier: "item.progress")
        let inside = picker.containing(NSPredicate(format: "label CONTAINS %@", name)).firstMatch
        let shows = eventually {
            inside.exists || picker.allElementsBoundByIndex.contains { "\($0.label) \($0.value ?? "")".contains(name) }
        }
        if !shows {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the progress does not show \(name)")
        }
    }

    /// The seeded task open from its row, on the day it is due.
    func openTask(_ app: XCUIApplication) {
        open(app, section: "agenda")
        let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch
        expect(app, row, "the task is not on the list")
        row.tap()
        expect(app, element(app, "item.title"), "the Item does not open")
    }

    /// The due time of the seeded task open in its edit, where it is 2026-03-05 10:00.
    func editDue(_ app: XCUIApplication) {
        openTask(app)
        element(app, "item.due.edit").tap()
        expect(app, app.datePickers.firstMatch, "the due time does not open")
    }

    /// Picks day of the month the calendar shows, below 10 as the time shown has the numbers from there on. Its days are
    /// named in full, as "Friday, March 6" or "3월 6일 금요일".
    func pick(_ app: XCUIApplication, day: Int) {
        let named = NSPredicate(format: "label MATCHES %@", "(.*\\D)?\(day)(\\D.*)?")
        let shown = app.datePickers.firstMatch.descendants(matching: .any).matching(named).firstMatch
        expect(app, shown, "the calendar shows no day \(day)")
        shown.tap()
    }

    /// What the due time picked does to the reminders. It is under the calendar, and a row out of sight may not be there.
    func moved(_ app: XCUIApplication) -> XCUIElement {
        let moved = reveal(app, element(app, "edit.moved"))
        expect(app, moved, "the day is not picked")
        return moved
    }

    /// #176 PR2: a task checked on the list, opened, and its due time moved with its reminder.
    func testACheckedTasksDueTimeIsMovedWithItsReminder() {
        let app = launch()
        open(app, section: "agenda")
        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        expect(app, check, "the task is not on the list")
        check.tap()
        XCTAssertTrue(eventually { check.isSelected }, "the task does not show checked")

        editDue(app)
        pick(app, day: 6)
        let moved = moved(app)
        XCTAssertTrue(eventually { moved.label.contains("옮긴 리마인더: 2026-03-06 08:00") }, moved.label)
        element(app, "edit.save").tap()

        XCTAssertTrue(gone(element(app, "edit.save")), "the edit does not close")
        let due = element(app, "item.due")
        XCTAssertTrue(eventually { "\(due.label) \(due.value ?? "")".contains("2026-03-06 10:00") }, due.debugDescription)
        expect(app, showing(app, "2026-03-06 08:00"), "the reminder did not move")
    }

    /// #176 decision 3: a due time picked goes only as the user says so. The sheet is not pulled down, nothing beside it
    /// takes the window, and it asks as it is closed.
    func testADueTimeBeingPickedIsNotSwipedAwayAndItsCloseAsksFirst() {
        let app = launch()
        let inbox = app.staticTexts.matching(identifier: "sidebar.inbox").firstMatch
        expect(app, inbox, "no sidebar")
        // Where it is on the screen: with the sheet over it, it may not be asked for.
        let beside = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: inbox.frame.midX, dy: inbox.frame.midY))
        editDue(app)
        pick(app, day: 6)
        let moved = moved(app)

        pullDown(app, sheet: "마감")
        XCTAssertFalse(eventually(within: 5) { !moved.exists }, "the edit was swiped away")
        beside.tap()
        XCTAssertFalse(eventually(within: 5) { !moved.exists }, "a section beside the sheet took the window")
        element(app, "edit.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the edit closes without asking")
        XCTAssertTrue(moved.exists, "the edit is gone")
        discard.tap()

        XCTAssertTrue(gone(moved), "the edit does not close")
        let due = element(app, "item.due")
        XCTAssertTrue(eventually { "\(due.label) \(due.value ?? "")".contains("2026-03-05 10:00") }, due.debugDescription)
    }

    /// #176 decision 3: a reminder of another Item, tapped while a due time is picked, waits until the edit is closed, and
    /// then its Item opens.
    func testAReminderTappedWhileADueTimeIsPickedWaitsForTheEdit() {
        let app = launch(later: "tap-note")
        editDue(app)
        let title = element(app, "item.title")
        XCTAssertTrue(title.label.contains("트리 복습"), title.label)
        pick(app, day: 6)
        _ = moved(app)

        comes()

        let waiting = element(app, "window.waiting")
        expect(app, waiting, "the window does not say an Item waits")
        element(app, "edit.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the edit closes without asking")
        discard.tap()
        XCTAssertTrue(gone(waiting), "the window still says an Item waits")
        expect(app, title, "no Item shows")
        XCTAssertTrue(eventually { title.label.contains("트리 정리") }, "the way was lost: \(title.label)")
    }

    // MARK: a new Item

    /// The form of a new Item open over the list, with title typed.
    func typeNew(_ app: XCUIApplication, _ title: String) -> XCUIElement {
        let add = button(app, "agenda.new")
        expect(app, add, "nothing makes a new Item")
        add.tap()
        let field = element(app, "new.title")
        expect(app, field, "the form does not open")
        field.tap()
        field.typeText(title)
        return field
    }

    /// The row of the list with both texts.
    func row(_ app: XCUIApplication, _ title: String, _ when: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH %@ AND label CONTAINS %@ AND label CONTAINS %@", "agenda.row.", title, when
        )).firstMatch
    }

    /// The switch itself: a tap in the middle of its row is on the label.
    func turnOn(_ app: XCUIApplication, _ identifier: String) {
        let toggle = app.switches[identifier]
        expect(app, toggle, "no switch \(identifier)")
        toggle.switches.firstMatch.tap()
    }

    /// #176 PR3: a task due today and a weekly event, each made from the list and shown there.
    func testATaskAndAWeeklyEventAreMadeFromTheList() {
        let app = launch()
        open(app, section: "agenda")
        let title = typeNew(app, "report")
        turnOn(app, "new.dated")
        expect(app, element(app, "new.start"), "a task with a due time shows none to pick")
        button(app, "new.save").tap()
        XCTAssertTrue(gone(title), "the form does not close")
        expect(app, row(app, "report", "마감 · 2026-03-05 10:00"), "no task due at the next hour is on the list")

        _ = typeNew(app, "club")
        app.buttons["행사"].tap()
        turnOn(app, "new.repeats")
        button(app, "new.save").tap()
        let trouble = element(app, "new.trouble")
        expect(app, trouble, "the form does not say that a weekday is missing")
        XCTAssertTrue(trouble.label.contains("요일"), trouble.label)
        // Thursday, the day it is.
        element(app, "new.weekday.4").tap()
        let count = reveal(app, element(app, "new.count"))
        expect(app, count, "the form does not say how many it makes")
        XCTAssertTrue(count.label.contains("1개"), count.label)
        XCTAssertTrue(gone(trouble), "the form still says that a weekday is missing")
        button(app, "new.save").tap()
        XCTAssertTrue(gone(title), "the form does not close")
        expect(app, row(app, "club", "2026-03-05 09:00 ~ 2026-03-05 10:00"), "no event from its start to its end is on the list")
    }

    /// #176 decision 3: what is typed goes only as the user says so.
    func testANewItemBeingTypedIsNotSwipedAwayAndItsCloseAsksFirst() {
        let app = launch()
        open(app, section: "agenda")
        let title = typeNew(app, "report")

        pullDown(app, sheet: "새 항목")
        XCTAssertFalse(eventually(within: 5) { !title.exists }, "the form was swiped away")
        element(app, "new.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the form closes without asking")
        discard.tap()
        XCTAssertTrue(gone(title), "the form does not close")
        XCTAssertFalse(showing(app, "report").exists, "what was thrown away was made")
    }

    /// #205: a save that fails after its form was closed is said over the list, which opens the form again as it was typed.
    func testANewItemThatFailsAfterItsFormWasClosedIsOpenedAgainFromTheList() {
        let app = launch(later: "pass", trouble: "full-disk")
        open(app, section: "agenda")
        let title = typeNew(app, "report")
        comes()
        button(app, "new.save").tap()
        expect(app, element(app, "new.saving"), "the save does not wait for the pass")
        XCTAssertFalse(button(app, "new.save").isEnabled, "it can be saved again while it is being stored")
        element(app, "new.close").tap()
        XCTAssertTrue(gone(title), "the form does not close")
        comes()

        let lost = element(app, "agenda.lost")
        expect(app, lost, "the new Item that failed was never said")
        XCTAssertTrue(lost.label.contains("report"), lost.label)
        button(app, "agenda.lost.open").tap()
        expect(app, title, "the form does not open again")
        XCTAssertEqual(title.value as? String, "report")
        XCTAssertTrue(gone(lost), "it is still said to be lost")
        let trouble = element(app, "new.trouble")
        expect(app, trouble, "the form opened again does not say that it is not stored")
        comes()
        button(app, "new.save").tap()
        XCTAssertTrue(gone(trouble), "the failure before is still said while it is being stored")
        comes()
        expect(app, trouble, "the form does not say that it failed again")
        XCTAssertEqual(title.value as? String, "report")
    }

    /// The form is the window's, kept as the system ends the app in the background.
    func testANewItemBeingTypedComesBackAsTheSystemMakesTheWindowAgain() {
        let app = launch()
        let title = element(app, "new.title")
        let back = relaunched(app, showing: title) {
            open(app, section: "agenda")
            _ = typeNew(app, "report")
        }
        XCTAssertTrue(back, "the form did not come back")
        XCTAssertEqual(title.value as? String, "report")

        // The state kept last is what the next test's window opens with.
        let closed = relaunched(app, showing: showing(app, "https://fake-hub.invalid")) {
            if title.exists {
                element(app, "new.close").tap()
                let discard = showing(app, "버리기")
                expect(app, discard, "the form closes without asking")
                discard.tap()
            }
            XCTAssertTrue(gone(title), "the form does not close")
            open(app, section: "link")
        }
        XCTAssertTrue(closed, "the window does not come back")
        open(app, section: "agenda")
        expect(app, element(app, "agenda.new"), "the list does not come back")
        XCTAssertFalse(eventually(within: 5) { title.exists }, "the form thrown away is still kept")
        open(app, section: "link")
    }

    /// #205: a due time being stored takes no second save, and the edit closes once it is.
    func testADueTimeBeingStoredCannotBeSavedAgain() {
        let app = launch(later: "pass")
        editDue(app)
        pick(app, day: 6)
        _ = moved(app)
        let save = button(app, "edit.save")
        XCTAssertTrue(save.isEnabled, "the due time picked cannot be saved")

        comes()
        save.tap()
        XCTAssertTrue(eventually { save.exists && !save.isEnabled }, "it can be saved again while it is being stored")
        XCTAssertFalse(eventually(within: 3) { !save.exists }, "the edit closed before it was stored")
        comes()

        XCTAssertTrue(gone(save), "the edit does not close")
    }

    /// #176 PR2: the progress and the reminders, each edited where it shows.
    func testATasksProgressAndRemindersAreEditedOnItsScreen() {
        let app = launch()
        openTask(app)
        let progress = button(app, "item.progress")
        expect(app, progress, "no progress to choose")
        progress.tap()
        let blocked = app.buttons["막힘"]
        expect(app, blocked, "the choices do not open")
        blocked.tap()
        XCTAssertTrue(gone(app.buttons["끝냄"]), "the choices do not close")
        expectProgress(app, "막힘")

        let remove = app.buttons.matching(NSPredicate(format: "label == %@", "2026-03-05 08:00 리마인더 지우기")).firstMatch
        expect(app, remove, "the reminder cannot be removed")
        remove.tap()
        XCTAssertTrue(gone(remove), "the reminder stays")

        element(app, "item.reminder.add").tap()
        expect(app, app.datePickers.firstMatch, "no reminder can be added")
        element(app, "edit.save").tap()
        let added = app.buttons.matching(NSPredicate(format: "label == %@", "2026-03-05 10:00 리마인더 지우기")).firstMatch
        expect(app, added, "the reminder is not added")
    }

    /// #219 re-review 1: a check that fails while the user is elsewhere is told as they come back, whichever sections they
    /// went through, and no more once they saw it and left.
    func testACheckThatFailsWhileTheUserIsElsewhereIsSaidOnReturnAndNoMoreOnceSeen() {
        let app = launch(later: "pass", trouble: "full-disk")
        open(app, section: "agenda")
        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        expect(app, check, "the task is not on the list")
        comes()
        check.tap()
        expect(app, element(app, "agenda.answer"), "the check does not wait for the pass")

        open(app, section: "notes")
        comes()
        // Its detail is read from the store as it opens, so it shows only once the pass that held the store ended.
        openLecture(app)
        open(app, section: "inbox")
        expect(app, element(app, "inbox.accept"), "the Inbox does not open")
        open(app, section: "agenda")
        let failed = element(app, "agenda.failed")
        expect(app, failed, "the check that failed was never said")

        open(app, section: "notes")
        open(app, section: "agenda")
        expect(app, check, "the list does not come back")
        XCTAssertTrue(gone(failed), "a failure seen and left is said again")
    }

    /// The app against the seeded Hub, on the day the task is due, doing later each time comes(_:) says.
    func launch(later: String? = nil, trouble: String? = nil) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubNow", "2026-03-05T00:00:00.000Z"]
            + (later.map { ["-UITestHubLater", $0] } ?? []) + (trouble.map { ["-UITestHubTrouble", $0] } ?? [])
        app.launch()
        return app
    }

    /// What the launch's -UITestHubLater names happens now.
    func comes() {
        CFNotificationCenterPostNotification(
            CFNotificationCenterGetDarwinNotifyCenter(), CFNotificationName("campuslife.uitest.later" as CFString), nil, nil, true
        )
    }

    func expect(_ app: XCUIApplication, _ element: XCUIElement, _ message: String) {
        if !element.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail(message)
        }
    }

    /// The seeded note open in its editor.
    func openNote(_ app: XCUIApplication) -> XCUIElement {
        open(app, section: "notes")
        let note = showing(app, "트리는 비선형 구조다.")
        expect(app, note, "the note is not on the list")
        note.tap()
        let title = element(app, "note.title")
        expect(app, title, "the note does not open")
        return title
    }

    /// The seeded record open, with text written anew in it.
    func writeAnew(_ app: XCUIApplication, _ typed: String) -> XCUIElement {
        open(app, section: "conflicts")
        let record = showing(app, "트리 정리")
        expect(app, record, "the record is not on the list")
        record.tap()
        let anew = app.buttons["새로 쓰기"]
        expect(app, anew, "the record does not open")
        anew.tap()
        let text = app.textViews.firstMatch
        expect(app, text, "there is nothing to write in")
        text.tap()
        text.typeText(typed)
        return text
    }

    /// Pulls the sheet titled title down from its bar, as a hand pulls a sheet away: a swipe that starts on a button there
    /// is a tap on it, and a short one within the title does not reach the sheet's dismissal.
    func pullDown(_ app: XCUIApplication, sheet title: String) {
        let bar = app.navigationBars[title]
        expect(app, bar, "no sheet \(title)")
        let from = bar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        from.press(forDuration: 0.1, thenDragTo: from.withOffset(CGVector(dx: 0, dy: 700)), withVelocity: .fast, thenHoldForDuration: 0)
    }

    /// #219 review 1: a reminder tapped while a conflict is written anew leaves the text, says its Item waits, and opens
    /// it once the text is gone.
    func testAReminderTappedWhileAConflictIsWrittenAnewWaitsForTheText() {
        let app = launch(later: "tap")
        let text = writeAnew(app, "merged ")

        comes()

        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")
        XCTAssertTrue((text.value as? String ?? "").contains("merged "), "the text is gone")
        app.buttons["닫기"].firstMatch.tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the sheet does not ask")
        discard.tap()
        expect(app, element(app, "item.title"), "the way was lost")
    }

    /// #219 review 9: what is written anew for a conflict goes only as the user says so, neither pulled down nor closed.
    func testAConflictWrittenAnewIsNotSwipedAwayAndItsCloseAsksFirst() {
        let app = launch()
        let text = writeAnew(app, "merged ")

        pullDown(app, sheet: "충돌 비교")
        XCTAssertFalse(eventually(within: 5) { !text.exists }, "the text was swiped away")
        app.buttons["닫기"].firstMatch.tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the sheet closes without asking")
        XCTAssertTrue((text.value as? String ?? "").contains("merged "), "the text is gone")

        discard.tap()
        XCTAssertTrue(gone(element(app, "conflict.resolve")), "the sheet does not close")
    }

    /// #219 review 9: a title typed for a capture is the window's. A tapped reminder waits for it, the user finds it again
    /// after going elsewhere, and the Item made of it lets the way go.
    func testATitleTypedForACaptureHoldsAWayAndIsThereAgainAfterGoingElsewhere() {
        let app = launch(later: "tap")
        open(app, section: "inbox")
        let title = element(app, "inbox.making.title")
        expect(app, title, "the memo is not in the Inbox")
        title.tap()
        title.typeText("room")

        comes()

        let waiting = element(app, "window.waiting")
        expect(app, waiting, "the window does not say an Item waits")
        XCTAssertEqual(title.value as? String, "room")

        // A row the keyboard does not cover.
        open(app, section: "capture")
        XCTAssertTrue(gone(title), "the Inbox does not go")
        open(app, section: "inbox")
        expect(app, title, "the Inbox does not come back")
        XCTAssertEqual(title.value as? String, "room")

        comes()
        expect(app, waiting, "the title found again holds no way")
        element(app, "inbox.making.make").tap()
        expect(app, element(app, "item.title"), "the way was lost")
    }

    /// #219 review 9: so is what is typed to reach the Hub.
    func testAnAddressTypedForTheHubHoldsAWayAndIsThereAgainAfterGoingElsewhere() {
        let app = launch(later: "tap")
        open(app, section: "link")
        let address = element(app, "pairing.url")
        expect(app, address, "no address to type")
        address.tap()
        address.typeText("other-hub.invalid")

        comes()

        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")
        XCTAssertEqual(address.value as? String, "other-hub.invalid")
        // A row the keyboard does not cover.
        open(app, section: "capture")
        XCTAssertTrue(gone(address), "\"Hub 연결\" does not go")
        open(app, section: "link")
        expect(app, address, "\"Hub 연결\" does not come back")
        XCTAssertEqual(address.value as? String, "other-hub.invalid")

        // Cleared to be typed again, it holds the window for as long as it is being typed.
        address.tap()
        address.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "other-hub.invalid".count))
        XCTAssertTrue(eventually { !((address.value as? String) ?? "").contains("other") }, "the address is not cleared")
        expect(app, app.keyboards.firstMatch, "the address is no longer being typed")
        comes()
        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")
        XCTAssertFalse(element(app, "item.title").waitForExistence(timeout: 5), "the way took the window from the address")

        // Left empty, it holds it no more, though the next field is entered.
        element(app, "pairing.code").tap()
        expect(app, element(app, "item.title"), "the empty address still holds the window")
    }

    /// Left cleared, with the focus still in it, the address holds no window as the user comes back and only taps it.
    func testAnAddressClearedBeforeGoingElsewhereHoldsNoWindowAsItIsTappedAgain() {
        let app = launch(later: "tap")
        open(app, section: "link")
        let address = element(app, "pairing.url")
        expect(app, address, "no address to type")
        address.tap()
        address.typeText("hub")
        address.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 3))
        open(app, section: "capture")
        XCTAssertTrue(gone(address), "\"Hub 연결\" does not go")
        open(app, section: "link")
        expect(app, address, "\"Hub 연결\" does not come back")
        address.tap()
        expect(app, app.keyboards.firstMatch, "the address is not focused")

        comes()

        expect(app, element(app, "item.title"), "an empty address nobody types in holds the window")
    }

    /// #239 decisions 6 and 7: while its accept is being stored the editor takes nothing and closes without a question; the
    /// failure is a line over the list, which opens it again as it was changed or throws it away.
    func testAnAcceptThatFailsAfterItsEditorWasClosedIsOpenedAgainFromTheInbox() {
        let app = launch(later: "pass", trouble: "full-disk")
        open(app, section: "inbox")
        let edit = element(app, "inbox.edit")
        expect(app, edit, "the Suggestion is not in the Inbox")
        edit.tap()
        let title = element(app, "accept.title")
        expect(app, title, "the accept editor does not open")
        title.tap()
        title.typeText(" 2")
        comes()
        button(app, "accept.send").tap()
        expect(app, element(app, "accept.storing"), "the accept does not wait for the pass")
        XCTAssertFalse(title.isEnabled, "the title can be changed while it is being stored")
        element(app, "accept.close").tap()
        XCTAssertTrue(gone(title), "the editor does not close")
        comes()

        let lost = element(app, "inbox.lost")
        expect(app, lost, "the accept that failed was never said")
        XCTAssertTrue(lost.label.contains("트리 순회 정리"), lost.label)
        button(app, "inbox.lost.open").tap()
        expect(app, title, "the editor does not open again")
        XCTAssertTrue((title.value as? String ?? "").contains(" 2"), "the edits are gone")
        XCTAssertTrue(title.isEnabled)
        XCTAssertTrue(gone(lost), "it is still said to be lost")

        comes()
        button(app, "accept.send").tap()
        expect(app, element(app, "accept.storing"), "the accept does not wait for the pass")
        element(app, "accept.close").tap()
        XCTAssertTrue(gone(title), "the editor does not close")
        comes()
        expect(app, lost, "the accept that failed again was never said")
        button(app, "inbox.lost.drop").tap()
        let discard = dropping(app, besides: "inbox.lost.drop")
        expect(app, discard, "the edits go without asking")
        XCTAssertTrue(lost.exists)
        discard.tap()
        XCTAssertTrue(gone(lost), "what was thrown away is still said")
        XCTAssertTrue(edit.exists, "the Suggestion is gone")
    }

    /// An accept with nothing changed fails while "버릴까요?" is asked of a line: its notice comes once the question is
    /// answered.
    func testAFailureThatComesUnderAQuestionIsSaidAfterIt() {
        let app = launch(later: "pass", trouble: "full-disk")
        open(app, section: "inbox")
        let edit = element(app, "inbox.edit")
        expect(app, edit, "the Suggestion is not in the Inbox")
        edit.tap()
        let title = element(app, "accept.title")
        expect(app, title, "the accept editor does not open")
        title.tap()
        title.typeText(" 2")
        comes()
        button(app, "accept.send").tap()
        expect(app, element(app, "accept.storing"), "the accept does not wait for the pass")
        element(app, "accept.close").tap()
        XCTAssertTrue(gone(title), "the editor does not close")
        comes()
        let lost = element(app, "inbox.lost")
        expect(app, lost, "the accept that failed was never said")

        comes()
        let accept = button(app, "inbox.accept")
        accept.tap()
        XCTAssertTrue(gone(accept), "the accept does not wait for the pass")
        button(app, "inbox.lost.drop").tap()
        let discard = dropping(app, besides: "inbox.lost.drop")
        expect(app, discard, "the edits go without asking")
        comes()
        _ = accept.waitForExistence(timeout: 5)
        discard.tap()

        let notice = app.alerts.firstMatch
        expect(app, notice, "the failure was never said")
        notice.buttons["확인"].tap()
        XCTAssertTrue(gone(notice), "the notice does not go")
        XCTAssertFalse(lost.exists, "what was thrown away is still said")
    }

    /// #239 decision 8: another device classifies the record a title is typed for: the title is a line over the list until
    /// the user throws it away.
    func testATitleWhoseRecordWasClassifiedElsewhereIsSaidOverTheInbox() {
        let app = launch(later: "classify")
        open(app, section: "inbox")
        let title = element(app, "inbox.making.title")
        expect(app, title, "the memo is not in the Inbox")
        title.tap()
        title.typeText("room")

        comes()

        let stray = element(app, "inbox.stray")
        expect(app, stray, "the title went without a word")
        XCTAssertTrue(stray.label.contains("room"), stray.label)
        XCTAssertTrue(gone(title), "the record is still there to classify")
        button(app, "inbox.stray.drop").tap()
        let discard = dropping(app, besides: "inbox.stray.drop")
        expect(app, discard, "the title goes without asking")
        discard.tap()
        XCTAssertTrue(gone(stray), "what was thrown away is still said")
    }

    /// #219 review 9: another device decides the card whose proposal is being changed here: the changes stay in front of
    /// the user, who is told that they go nowhere.
    func testASuggestionDecidedElsewhereWhileItIsEditedKeepsTheEdits() {
        let app = launch(later: "decide")
        open(app, section: "inbox")
        let edit = element(app, "inbox.edit")
        expect(app, edit, "the Suggestion is not in the Inbox")
        edit.tap()
        let title = element(app, "accept.title")
        expect(app, title, "the accept editor does not open")
        title.tap()
        title.typeText(" 2")

        comes()

        expect(app, element(app, "accept.decided"), "the editor does not say that the card was decided")
        XCTAssertTrue((title.value as? String ?? "").contains(" 2"), "the edits are gone")
        XCTAssertFalse(button(app, "accept.send").isEnabled)
        element(app, "accept.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the editor does not ask")
        discard.tap()
        XCTAssertTrue(gone(title), "the editor does not close")
    }

    /// The system makes a window again on "할 일" itself: it is a window that shows the list, so it answers a check.
    func testACheckIsAnsweredInAWindowMadeAgainOnTheList() {
        let app = launch()
        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        XCTAssertTrue(relaunched(app, showing: check) { open(app, section: "agenda") }, "the list did not come back")
        check.tap()
        expect(app, element(app, "agenda.answer"), "the window made again answers no check")

        // The state kept last is what the next test's window opens with.
        XCTAssertTrue(
            relaunched(app, showing: showing(app, "https://fake-hub.invalid")) { open(app, section: "link") }, "the list is still kept"
        )
    }

    func testAReminderTappedWhileASuggestionIsEditedWaitsForTheEdits() {
        let app = launch(later: "tap")
        open(app, section: "inbox")
        let edit = element(app, "inbox.edit")
        expect(app, edit, "the Suggestion is not in the Inbox")
        edit.tap()
        let title = element(app, "accept.title")
        expect(app, title, "the accept editor does not open")
        title.tap()
        title.typeText(" 2")

        comes()

        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")
        element(app, "accept.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the editor does not ask")
        discard.tap()
        expect(app, element(app, "item.title"), "the way was lost")
    }

    /// An accept editor in which nothing was changed has nothing to lose either: the way takes the window, and the editor is
    /// not open as the user comes back.
    func testAnEditorWithNothingChangedIsGoneAsTheUserComesBackToTheInbox() {
        let app = launch(later: "tap")
        open(app, section: "inbox")
        let edit = element(app, "inbox.edit")
        expect(app, edit, "the Suggestion is not in the Inbox")
        edit.tap()
        let title = element(app, "accept.title")
        expect(app, title, "the accept editor does not open")

        comes()

        expect(app, element(app, "item.title"), "the reminder does nothing")
        XCTAssertTrue(gone(title), "the editor stays over the Item")
        open(app, section: "inbox")
        expect(app, edit, "the Inbox does not come back")
        XCTAssertFalse(title.waitForExistence(timeout: 5), "the editor opened again by itself")
    }

    /// #219 review 2: a note merely open has nothing to lose.
    func testAReminderTappedWhileANoteIsOnlyReadOpensItsItem() {
        let app = launch(later: "tap")
        _ = openNote(app)

        comes()

        expect(app, element(app, "item.title"), "the reminder does nothing")
        XCTAssertTrue(gone(element(app, "note.title")))
    }

    /// #219 re-review 2: a text cleared to be typed again is still being written; closed, the editor lets the way go.
    func testAWayDoesNotTakeTheWindowWhileTheTextIsClearedToBeTypedAgain() {
        let app = launch(later: "tap")
        open(app, section: "notes")
        app.buttons["새 노트"].tap()
        let title = element(app, "note.title")
        expect(app, title, "no new note opens")
        title.tap()
        title.typeText("ab")
        comes()
        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")

        title.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 2))

        XCTAssertFalse(element(app, "item.title").waitForExistence(timeout: 5), "the way took the window from the editor")
        XCTAssertTrue(title.exists)
        XCTAssertTrue(element(app, "window.waiting").exists, "the window no longer says that the Item waits")
        app.buttons["닫기"].firstMatch.tap()
        expect(app, element(app, "item.title"), "the way was lost")
    }

    /// A way declined, and one left behind by going elsewhere, moves the window no more.
    func testAWayDeclinedOrLeftBehindDoesNotMoveTheWindow() {
        let app = launch(later: "tap")
        let title = openNote(app)
        title.tap()
        title.typeText(" 2")
        let waiting = element(app, "window.waiting")

        comes()
        expect(app, waiting, "the window does not say an Item waits")
        element(app, "window.decline").tap()
        XCTAssertTrue(gone(waiting), "the declined way still waits")

        comes()
        expect(app, waiting, "a second reminder does not wait")
        showing(app, "이 노트에 열린 충돌이 있습니다").tap()
        let discard = showing(app, "저장 안 함")
        expect(app, discard, "the editor does not ask")
        discard.tap()
        expect(app, element(app, "conflict.resolve"), "the conflict does not open")
        XCTAssertFalse(element(app, "item.title").waitForExistence(timeout: 5), "the way left behind moved the window")
    }

    /// #219 review 11: a file another app opens here is taken in, and the window stays with the text typed in it.
    func testAFileOpenedInTheAppWhileANoteIsWrittenKeepsTheText() {
        let app = launch(later: "open")
        open(app, section: "notes")
        app.buttons["새 노트"].tap()
        let title = element(app, "note.title")
        expect(app, title, "no new note opens")
        title.tap()
        title.typeText("draft")

        comes()

        expect(app, element(app, "window.received"), "the window does not say the file came")
        XCTAssertEqual(title.value as? String, "draft")
        app.buttons["닫기"].firstMatch.tap()
        let discard = showing(app, "저장 안 함")
        expect(app, discard, "the editor does not ask")
        discard.tap()
        XCTAssertFalse(element(app, "capture.import").waitForExistence(timeout: 3), "the file took the window")
        open(app, section: "capture")
        expect(app, showing(app, "합성 공유자료.pdf"), "the file was not taken in")
    }

    func testAFileOpenedInTheAppWithNothingTypedShowsWhereItWent() {
        let app = launch(later: "open")
        open(app, section: "agenda")

        comes()

        expect(app, showing(app, "합성 공유자료.pdf"), "\"수집\" does not show the file")
    }

    /// #176 decision 9: the Item open is the window's, kept as the system ends the app in the background.
    func testTheItemOpenComesBackAsTheSystemMakesTheWindowAgain() {
        let app = launch()
        let title = element(app, "item.title")
        let back = relaunched(app, showing: title) {
            open(app, section: "agenda")
            let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch
            expect(app, row, "the task is not on the list")
            row.tap()
            expect(app, title, "the Item does not open")
        }
        XCTAssertTrue(back, "the Item open did not come back")

        // The state kept last is what the next test's window opens with.
        let closed = relaunched(app, showing: showing(app, "https://fake-hub.invalid")) {
            if title.exists { app.buttons["BackButton"].firstMatch.tap() }
            XCTAssertTrue(gone(title), "the Item does not close")
            open(app, section: "link")
        }
        XCTAssertTrue(closed, "the Item closed is still kept")
    }

    /// Takes steps, ends the app in the background, where the system keeps its windows' state, and launches it again;
    /// false when shown never shows. The system does not say when it has kept the state, and it suspends no app under
    /// test, so a launch that came too early is made up for by one that leaves it more time.
    func relaunched(_ app: XCUIApplication, showing shown: XCUIElement, after steps: () -> Void) -> Bool {
        for seconds: TimeInterval in [3, 10, 30] {
            steps()
            XCUIDevice.shared.press(.home)
            XCTAssertTrue(app.wait(for: .runningBackground, timeout: Self.wait))
            RunLoop.current.run(until: Date().addingTimeInterval(seconds))
            app.terminate()
            app.launch()
            if shown.waitForExistence(timeout: Self.wait) { return true }
        }
        return false
    }

    func testAnItemWithAnOpenConflictLeadsToItsRecord() {
        let app = launch(trouble: "conflicts-on-task")
        open(app, section: "agenda")
        expect(app, showing(app, "다른 기기의 값과 충돌함"), "the row says nothing of the conflict")
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch.tap()
        let conflict = element(app, "item.conflict")
        expect(app, conflict, "the Item says nothing of the conflict")
        conflict.tap()
        expect(app, element(app, "conflict.resolve"), "the conflict does not open")
    }

    /// #16 PR8c review: the accept editor with a change is not swiped away, its close asks first, and a pdf_page
    /// evidence opens that page in "Hub의 자료".
    func testAnEditedSuggestionIsNotSwipedAwayAndItsEvidenceOpensItsPage() {
        let app = launch("seeded")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "새 항목: 트리 순회 정리").waitForExistence(timeout: Self.wait))

        let edit = element(app, "inbox.edit")
        XCTAssertTrue(edit.waitForExistence(timeout: Self.wait))
        edit.tap()
        let title = element(app, "accept.title")
        XCTAssertTrue(title.waitForExistence(timeout: Self.wait))
        title.tap()
        title.typeText(" 2")

        pullDown(app, sheet: "새 항목: 트리 순회 정리")
        if !title.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the editor with a change was swiped away")
        }
        let close = element(app, "accept.close")
        XCTAssertTrue(close.waitForExistence(timeout: Self.wait))
        close.tap()
        let discard = showing(app, "버리기")
        XCTAssertTrue(discard.waitForExistence(timeout: Self.wait))
        discard.tap()
        XCTAssertTrue(gone(element(app, "accept.send")), "the editor does not close")

        let evidence = element(app, "inbox.evidence")
        XCTAssertTrue(evidence.waitForExistence(timeout: Self.wait))
        evidence.tap()
        let page = element(app, "pdf-page")
        XCTAssertTrue(page.waitForExistence(timeout: Self.wait))
        XCTAssertEqual(page.label, "2 / 3쪽")
    }

    /// #16 PR8c re-review: the Inbox row's badge is what RootView hands it of the Inbox, and drops once a card is decided.
    func testTheInboxRowsBadgeCountsWhatWaitsAndDropsOnceACardIsDecided() {
        let app = launch("seeded")
        open(app, section: "inbox")
        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait))
        var before = 0
        if !eventually({ before = badge(app, "inbox"); return before >= 1 }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the Inbox row shows no badge while a card waits")
        }

        accept.tap()

        XCTAssertTrue(showing(app, "수락함: 트리 순회 정리").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(eventually { badge(app, "inbox") == before - 1 }, "the badge is \(badge(app, "inbox")), from \(before)")
    }

    /// #16 PR8c re-review: a date the proposal lacks is given by "날짜 고르기", and the Hub takes it in the accept's edits.
    func testADateTheProposalLacksIsPickedAndTheHubTakesItInTheEdits() {
        let app = launch("seeded")
        open(app, section: "inbox")
        let edit = element(app, "inbox.edit")
        XCTAssertTrue(edit.waitForExistence(timeout: Self.wait))
        edit.tap()
        let pick = element(app, "accept.due_at.pick")
        XCTAssertTrue(pick.waitForExistence(timeout: Self.wait))

        pick.tap()

        XCTAssertTrue(element(app, "accept.due_at").waitForExistence(timeout: Self.wait), "no date after 날짜 고르기")
        let send = button(app, "accept.send")
        XCTAssertTrue(send.isEnabled)
        send.tap()
        XCTAssertTrue(showing(app, "수락함: 트리 순회 정리").waitForExistence(timeout: Self.wait))
        let took = element(app, "uitest.took")
        XCTAssertTrue(took.waitForExistence(timeout: Self.wait), "the Hub shows no edits it took")
        XCTAssertTrue(took.label.contains("\"due_at\""), took.label)
    }

    /// #16 PR8c re-review: a card whose decision the Hub refused offers "다시 결정" and no decision; that brings the
    /// decisions back.
    func testARefusedCardOffersDecidingAgainAndThenItsDecisions() {
        let app = launch("seeded", trouble: "refuses-decisions")
        open(app, section: "inbox")
        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait))

        accept.tap()

        let again = element(app, "inbox.again")
        XCTAssertTrue(again.waitForExistence(timeout: Self.wait), "no 다시 결정 on the refused card")
        XCTAssertTrue(gone(element(app, "inbox.accept")))
        XCTAssertTrue(gone(element(app, "inbox.edit")))
        XCTAssertTrue(gone(element(app, "inbox.dismiss")))
        again.tap()
        XCTAssertTrue(element(app, "inbox.accept").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(element(app, "inbox.dismiss").exists)
        XCTAssertTrue(gone(element(app, "inbox.again")))
    }

    /// #16 PR8c re-review: an excerpt whose body did not come offers "다시 시도", and that brings it.
    func testAnExcerptThatDidNotComeComesOnRetry() {
        let app = launch("seeded", trouble: "drops-first-excerpt")
        open(app, section: "inbox")
        let retry = element(app, "inbox.retry")
        XCTAssertTrue(retry.waitForExistence(timeout: Self.wait), "no 다시 시도 on the excerpt that did not come")
        XCTAssertFalse(showing(app, "3월 16일까지").exists)

        retry.tap()

        XCTAssertTrue(showing(app, "3월 16일까지").waitForExistence(timeout: Self.wait), "the excerpt did not come on 다시 시도")
        XCTAssertTrue(gone(element(app, "inbox.retry")))
    }

    /// The UI test runner never answers the permission dialog, so this simulator has not been asked.
    func testTheAlarmScreenSaysAlarmsCannotRingBeforePermissionIsAsked() {
        let app = launch("pairing")
        open(app, section: "alarms")

        XCTAssertTrue(showing(app, "알림을 아직 허용하지 않아").waitForExistence(timeout: Self.wait))
    }

    // MARK: 수집 (#16 PR6 6b)

    /// Today in Asia/Seoul, as the import sheet dates a lecture.
    static func today() -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "Asia/Seoul")!
        let parts = calendar.dateComponents([.year, .month, .day], from: Date())
        return String(format: "%04d-%02d-%02d", parts.year!, parts.month!, parts.day!)
    }

    /// The newest row of the "수집" list.
    func newestCapture(_ app: XCUIApplication) -> XCUIElement {
        element(app, "capture.row")
    }

    /// "가져오기" into the lecture of 자료구조 on a day picked in the sheet: -UITestHubDay starts the sheet on 2026-03-09,
    /// as if picked there, and -UITestHubPicks hands a synthetic PDF to the import function the file picker's answer goes
    /// to. The row says 보냄 once UITestHub took the upload and the commit, and "강의" shows that day's session, not today's.
    func testAFileImportedIntoTheLectureOfThePickedDayIsSentAndMakesThatDaysSession() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubPicks", "pdf", "-UITestHubDay", "2026-03-09"]
        app.launch()
        open(app, section: "capture")
        let importing = element(app, "capture.import")
        XCTAssertTrue(importing.waitForExistence(timeout: Self.wait), "no 가져오기 on 수집")
        importing.tap()

        let course = element(app, "capture.course.자료구조")
        XCTAssertTrue(course.waitForExistence(timeout: Self.wait), "the import sheet offers no 자료구조")
        course.tap()
        let pick = element(app, "capture.pick")
        XCTAssertTrue(pick.waitForExistence(timeout: Self.wait))
        pick.tap()

        let row = newestCapture(app)
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no row for the import")
        XCTAssertTrue(row.label.contains("합성 강의자료.pdf"), row.label)
        if !eventually({ row.label.contains("보냄") }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the import is not sent: \(row.label)")
        }
        open(app, section: "lectures")
        XCTAssertTrue(showing(app, "자료구조 2026-03-09").waitForExistence(timeout: Self.wait), "no session of the picked day")
        XCTAssertFalse(showing(app, "자료구조 \(Self.today())").exists, "a session of today")
    }

    /// "붙여넣기" makes a Capture of the URL pasted; the Hub refuses its commit, the row says 확인 필요, and its
    /// "버리기" says what goes and takes it away once the user says yes.
    func testPastedTextTheHubRefusesIsDiscardedFromItsRow() {
        UIPasteboard.general.string = "https://example.invalid/refused-notice"
        let app = launch("seeded", trouble: "refuses-captures")
        open(app, section: "capture")
        var paste = element(app, "capture.paste")
        if !paste.waitForExistence(timeout: Self.wait) {
            paste = app.buttons.matching(NSPredicate(format: "label IN %@", ["Paste", "붙여넣기"])).firstMatch
        }
        XCTAssertTrue(paste.waitForExistence(timeout: Self.wait), "no 붙여넣기 on 수집")
        paste.tap()

        let row = newestCapture(app)
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no row for the paste")
        XCTAssertTrue(row.label.contains("https://example.invalid/refused-notice"), row.label)
        if !eventually({ row.label.contains("확인 필요") }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the refused paste does not say 확인 필요: \(row.label)")
        }
        let discard = element(app, "capture.discard")
        XCTAssertTrue(discard.waitForExistence(timeout: Self.wait), "no 버리기 on the refused row")
        discard.tap()
        let question = app.alerts["이 기록을 버릴까요?"]
        expect(app, question, "버리기 asks nothing")
        XCTAssertTrue(saying(question, "https://example.invalid/refused-notice · ").exists, "the question does not name the paste")
        XCTAssertTrue(saying(question, "적어 둔 링크나 메모가 지워집니다.").exists, "the question does not say that the link goes")
        XCTAssertFalse(saying(question, "원본").exists, "the question speaks of an original")
        question.buttons["취소"].tap()
        XCTAssertTrue(gone(question), "the question does not go")
        XCTAssertTrue(row.exists, "취소 takes the row away")
        discard.tap()
        expect(app, question, "버리기 asks no second time")
        question.buttons["버리기"].tap()

        XCTAssertTrue(eventually { !self.newestCapture(app).exists }, "the discarded row stays")
        XCTAssertTrue(showing(app, "아직 담은 것이 없습니다").exists)
    }

    /// The text of question that contains words.
    func saying(_ question: XCUIElement, _ words: String) -> XCUIElement {
        question.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", words)).firstMatch
    }

    static let waiting = "이어 줄 대상이 아직 Hub에 없습니다. 돌아오면 저절로 다시 보냅니다."
    static let unlessDropped = "버리지 않으면, 이어 줄 대상이 Hub에 돌아올 때 저절로 다시 보냅니다."

    /// A file imported into a lecture that the Hub does not have, as after a restore: its row says that it waits, "버리기"
    /// says that the original goes, and as the lecture comes back while that is asked, a yes deletes nothing: the row says so
    /// until the screen is left, and the file is sent (#253).
    func testAFileWhoseLectureComesBackWhileItsDropIsAskedIsKeptAndSent() {
        let app = XCUIApplication()
        app.launchArguments = [
            "-UITestHub", "seeded", "-UITestHubPicks", "pdf", "-UITestHubTrouble", "misses-items", "-UITestHubLater", "items",
        ]
        app.launch()
        open(app, section: "capture")
        let importing = element(app, "capture.import")
        expect(app, importing, "no 가져오기 on 수집")
        importing.tap()
        let course = element(app, "capture.course.자료구조")
        expect(app, course, "the import sheet offers no 자료구조")
        course.tap()
        element(app, "capture.pick").tap()
        let row = newestCapture(app)
        expect(app, row, "no row for the import")
        XCTAssertTrue(eventually { row.label.contains("확인 필요") }, "the import is not refused: \(row.label)")
        XCTAssertTrue(row.label.contains(Self.waiting), "the row does not say that it waits: \(row.label)")

        element(app, "capture.discard").tap()
        let question = app.alerts["이 기록을 버릴까요?"]
        expect(app, question, "버리기 asks nothing")
        XCTAssertTrue(saying(question, "합성 강의자료.pdf · ").exists, "the question does not name the file")
        XCTAssertTrue(saying(question, "이 iPad에 있는 원본도 지워지고").exists, "the question does not say that the original goes")
        XCTAssertTrue(saying(question, Self.unlessDropped).exists, "the question does not say that it goes again unless it is dropped")
        comes()
        // The pass the lecture comes with; the list under the question may not be read meanwhile.
        _ = eventually(within: 8) { row.exists && !row.label.contains("확인 필요") }
        question.buttons["버리기"].tap()

        XCTAssertTrue(gone(question), "the question does not go")
        let left = "그 사이 이 기록이 달라져 버리지 않았습니다."
        XCTAssertTrue(eventually { row.exists && row.label.contains(left) }, "nothing says that the file stays")
        open(app, section: "notes")
        open(app, section: "capture")
        expect(app, row, "수집 does not come back")
        XCTAssertFalse(row.label.contains(left), "what was seen and left is said again")
        comes()
        XCTAssertTrue(eventually { row.exists && row.label.contains("보냄") }, "the file is not sent: \(row.label)")
    }

    /// "확인 필요" with the link from an Item to the record it was made of, both refused: the Item, and so the link that
    /// waits for it. Its row says so.
    func refusedLink(_ app: XCUIApplication) -> XCUIElement {
        open(app, section: "inbox")
        let title = element(app, "inbox.making.title")
        expect(app, title, "the memo is not in the Inbox")
        title.tap()
        title.typeText("room")
        element(app, "inbox.making.make").tap()
        // A row the keyboard does not cover.
        open(app, section: "capture")
        open(app, section: "rejected")
        let row = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "연결 만들기")).firstMatch
        expect(app, row, "the link is not in 확인 필요")
        XCTAssertTrue(row.label.contains(Self.waiting), "the row does not say that it waits: \(row.label)")
        return row
    }

    /// "버리기" on the sheet that shows a link asks once the sheet has gone, and drops the link alone (#253).
    func testALinkIsDroppedFromItsSheetOnceTheUserSaysYes() {
        let app = launch("seeded", trouble: "misses-items")
        let row = refusedLink(app)
        row.tap()
        let sheet = app.navigationBars["연결 만들기"]
        expect(app, sheet, "the link does not open")
        button(app, "rejected.discard").tap()
        XCTAssertTrue(gone(sheet), "the sheet does not go")

        let discard = dropping(app, besides: "rejected.discard")
        expect(app, discard, "버리기 on the sheet asks nothing")
        discard.tap()

        XCTAssertTrue(gone(row), "the link dropped stays")
        XCTAssertTrue(showing(app, "항목 만들기").exists, "the Item goes with it")
    }

    /// The Item comes back while the drop of its link is asked: the question says that the link goes again by itself, and
    /// once it did, a yes does not drop it, and the list says so (#253).
    func testALinkWhoseItemComesBackWhileItsDropIsAskedIsSaidToStay() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubTrouble", "misses-items", "-UITestHubLater", "items"]
        app.launch()
        let row = refusedLink(app)
        row.swipeLeft()
        let drop = button(app, "rejected.discard")
        expect(app, drop, "a swipe shows no 버리기")
        drop.tap()
        let discard = dropping(app, besides: "rejected.discard")
        expect(app, discard, "버리기 asks nothing")
        XCTAssertTrue(showing(app, "연결 만들기 · ").exists, "the question does not name the link")
        XCTAssertTrue(showing(app, Self.unlessDropped).exists, "the question does not say that it goes again unless it is dropped")
        comes()
        // The pass the Item comes with; the list under the question may not be read meanwhile.
        _ = eventually(within: 8) { false }
        discard.tap()

        let said = showing(app, "그 사이 Hub로 다시 보낸 변경이라 버리지 않았습니다.")
        XCTAssertTrue(said.waitForExistence(timeout: Self.wait), "nothing says that the link stays")
        XCTAssertFalse(row.exists, "the link is still refused")
        open(app, section: "notes")
        open(app, section: "rejected")
        expect(app, showing(app, "항목 만들기"), "확인 필요 does not come back")
        XCTAssertFalse(said.exists, "what was seen and left is said again")
    }

    /// The Hub refuses the link anew while its drop is asked: a yes does not drop it, and its row says so (#253).
    func testALinkRefusedAnewWhileItsDropIsAskedStaysAndItsRowSaysSo() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubTrouble", "misses-items", "-UITestHubLater", "items-no-links"]
        app.launch()
        let row = refusedLink(app)
        row.swipeLeft()
        button(app, "rejected.discard").tap()
        let discard = dropping(app, besides: "rejected.discard")
        expect(app, discard, "버리기 asks nothing")
        // The pass the Item comes with, and the one that sends the link again.
        for _ in 0..<2 {
            comes()
            _ = eventually(within: 5) { false }
        }
        discard.tap()

        XCTAssertTrue(
            eventually { row.exists && row.label.contains("그 사이 이 변경이 달라져 버리지 않았습니다.") }, "the row does not say that the link stays"
        )
        XCTAssertFalse(row.label.contains(Self.waiting), "the link still waits: \(row.label)")
    }

    // MARK: 저장 공간 (#168)

    /// "공간 확보" warns that the original of a file just sent is only on the laptop, as UITestHub makes no backup, and
    /// drops it once the user agrees; its Capture leaves "수집" with it.
    func testFreeingUpSpaceWarnsOfWhatIsOnlyOnTheLaptopAndDropsIt() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubPicks", "pdf"]
        app.launch()
        open(app, section: "capture")
        let importing = element(app, "capture.import")
        XCTAssertTrue(importing.waitForExistence(timeout: Self.wait), "no 가져오기 on 수집")
        importing.tap()
        let pick = element(app, "capture.pick")
        XCTAssertTrue(pick.waitForExistence(timeout: Self.wait))
        pick.tap()
        let row = newestCapture(app)
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no row for the import")
        XCTAssertTrue(eventually { row.label.contains("보냄") }, "the import is not sent: \(row.label)")

        open(app, section: "storage")
        XCTAssertTrue(showing(app, "Hub 백업에 들지 않은 원본 1개").waitForExistence(timeout: Self.wait), "no line on what no backup holds")
        let free = element(app, "storage.free")
        XCTAssertTrue(free.waitForExistence(timeout: Self.wait), "no 공간 확보")
        free.tap()
        let alert = app.alerts.firstMatch
        XCTAssertTrue(alert.waitForExistence(timeout: Self.wait), "공간 확보 asked nothing")
        let warning = alert.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "그중 1개는 아직 Hub 백업에 들지 않아 노트북에만")).firstMatch
        if !warning.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the question does not say the original is only on the laptop")
        }
        alert.buttons["지우기"].tap()

        XCTAssertTrue(showing(app, "원본 1개를 지웠습니다.").waitForExistence(timeout: Self.wait), "nothing says the original went")
        XCTAssertTrue(gone(showing(app, "Hub 백업에 들지 않은 원본")), "the original is still planned")
        open(app, section: "capture")
        XCTAssertTrue(showing(app, "아직 담은 것이 없습니다").waitForExistence(timeout: Self.wait), "the Capture whose original went stays")
    }

    /// The cards of has-cards on the day of the seeded task, with the size of text the system is set to, if any.
    func launchCards(textSize: String? = nil) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubTrouble", "has-cards", "-UITestHubNow", "2026-03-05T00:00:00.000Z"]
            + (textSize.map { ["-UIPreferredContentSizeCategoryName", $0] } ?? [])
        app.launch()
        return app
    }

    /// The card front asked about, its answer asked for.
    func turn(_ app: XCUIApplication, _ front: String, showing answer: String) {
        XCTAssertTrue(eventually { element(app, "cards.front").label == front }, "\(front) is not asked about")
        reveal(app, button(app, "cards.reveal")).tap()
        expect(app, element(app, "cards.answer"), "the answer does not show")
        XCTAssertEqual(element(app, "cards.answer").label, answer)
    }

    /// #210: a course's cards reviewed to the end at the largest text size, each button by what VoiceOver says of it.
    func testACoursesCardsAreReviewedToTheEndAtTheLargestTextSize() {
        let app = launchCards(textSize: "UICTContentSizeCategoryAccessibilityXXXL")
        XCTAssertTrue(eventually { badge(app, "cards") == 3 }, "the row does not count the cards due")
        open(app, section: "cards")
        let course = button(app, "cards.course")
        expect(app, course, "no course can be chosen")
        course.tap()
        let chosen = app.buttons["자료구조"].firstMatch
        expect(app, chosen, "the course is not among the choices")
        chosen.tap()
        let start = reveal(app, button(app, "cards.start"))
        expect(app, start, "no review can begin")
        XCTAssertTrue(eventually { start.label == "오늘 복습 시작 · 2장" }, start.label)
        start.tap()

        turn(app, "트리의 뿌리는 몇 개인가?", showing: "하나")
        let good = reveal(app, button(app, "cards.rate.good"))
        XCTAssertEqual(good.label, "보통, 다음 복습 내일")
        good.tap()
        turn(app, "잎이란?", showing: "자식이 없는 노드")
        reveal(app, button(app, "cards.rate.again")).tap()

        expect(app, element(app, "cards.ended"), "the review does not end")
        XCTAssertTrue(eventually { element(app, "cards.rated").label == "2장을 복습했습니다." }, element(app, "cards.rated").label)
        XCTAssertTrue(gone(element(app, "cards.storing")), "the answers are still being stored")
        XCTAssertTrue(eventually { badge(app, "cards") == 1 }, "the cards answered are still counted as due")
        reveal(app, button(app, "cards.close")).tap()
        expect(app, reveal(app, element(app, "cards.none-due")), "the list does not say that none is due")
    }

    /// #210 decision 9: a card's evidence opens its page, and the way back is to the same card, its answer still open.
    func testACardsEvidenceOpensItsPageAndTheCardIsThereAsItWasOnReturn() {
        let app = launchCards()
        open(app, section: "cards")
        let start = button(app, "cards.start")
        expect(app, start, "no review can begin")
        start.tap()
        XCTAssertTrue(eventually { element(app, "cards.front").exists })
        XCTAssertFalse(element(app, "cards.evidence").exists, "the evidence shows before the answer")
        turn(app, "트리의 뿌리는 몇 개인가?", showing: "하나")
        button(app, "cards.evidence").tap()

        expect(app, element(app, "pdf-page"), "the evidence opened no PDF")
        XCTAssertEqual(element(app, "pdf-page").label, "2 / 3쪽")
        // The document covers the sidebar.
        app.buttons["닫기"].firstMatch.tap()
        XCTAssertTrue(gone(element(app, "pdf-page")), "the document does not close")
        open(app, section: "cards")
        expect(app, element(app, "cards.answer"), "the card is not as it was left")
        XCTAssertEqual(element(app, "cards.front").label, "트리의 뿌리는 몇 개인가?")
    }
}
