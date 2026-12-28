import UIKit
import XCTest

/// Documents and handwriting, lectures, notes and cards, and what comes in and is suggested from it: "수집", the Inbox
/// and its accept editor, conflicts, and what a tapped reminder or a file opened here does to text typed there.
///
/// CI runs this class in one simulator job and every other class in the other (ipados.yml).
final class StudyUITests: UITestCase {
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
        XCTAssertTrue(note.isHittable, "the notes are not beside the document")
    }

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
        XCTAssertTrue(evidence.isHittable, "the lecture is not beside its recording")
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
        XCTAssertTrue(revealBeside(app, recording).isHittable, "the lecture is not beside its recording")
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
        XCTAssertTrue(evidence.isHittable, "the card is not beside its evidence")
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

    /// #210 decision 9: a card's evidence opens its page beside the card, whose answer stays open there and once the user has
    /// been elsewhere.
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
        XCTAssertTrue(element(app, "cards.answer").isHittable, "the card is not beside its evidence")
        app.buttons["닫기"].firstMatch.tap()
        XCTAssertTrue(gone(element(app, "pdf-page")), "the document does not close")
        open(app, section: "notes")
        XCTAssertTrue(gone(element(app, "cards.answer")))
        open(app, section: "cards")
        expect(app, element(app, "cards.answer"), "the card is not as it was left")
        XCTAssertEqual(element(app, "cards.front").label, "트리의 뿌리는 몇 개인가?")
    }
}
