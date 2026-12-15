import XCTest

/// Walks through the app against UITestHub, the Debug build's Hub inside the app (#16 PR8 decision 8): pairing with a
/// typed code, a course's PDF opened at its page, a conflict resolved by taking the value it kept, the alarm screen
/// saying alarms cannot ring before permission is asked, a Suggestion accepted from the Inbox, the accept editor and
/// evidence of one, the Inbox row's badge, a date picked in the editor, a refused card decided again and an excerpt
/// asked again.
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

    /// Whatever shows text: a row's button carries the texts of its label, so a text is looked for in labels.
    func showing(_ app: XCUIApplication, _ text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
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
        XCTAssertFalse(showing(app, "아직 연결된 Hub가 없습니다.").exists)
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

    /// #16 PR8d: 강의 → the session → its AI note, the model's text as written → a citation of the recording plays it
    /// beside its transcript, the line heard there marked, and a tap on another line plays from it.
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
        XCTAssertTrue(eventually { first.value as? String == "지금" }, "the line heard at 0:01 is not marked: \(String(describing: first.value))")

        let second = element(app, "transcript.line.1")
        second.tap()
        XCTAssertTrue(eventually { second.value as? String == "지금" }, "a tap on a line did not play from it")
        XCTAssertNotEqual(first.value as? String, "지금")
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
        XCTAssertFalse(showing(app, "트리 정리").exists)
        open(app, section: "notes")
        let body = showing(app, "트리는 계층을 이루는 비선형 구조다.")
        XCTAssertTrue(body.waitForExistence(timeout: Self.wait))
    }

    func testAcceptingASuggestionFromTheInboxMakesItsItem() {
        let app = launch("seeded")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "새 항목: 트리 순회 정리").waitForExistence(timeout: Self.wait))

        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait))
        accept.tap()

        XCTAssertTrue(showing(app, "수락함: 트리 순회 정리").waitForExistence(timeout: Self.wait))
        XCTAssertFalse(element(app, "inbox.accept").exists)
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

        // A long drag down from the sheet's title, as a hand pulls a sheet away: a swipe that starts on its "수락" button
        // is a tap on it, and a short one within the title does not reach the sheet's dismissal.
        let bar = app.navigationBars["새 항목: 트리 순회 정리"]
        XCTAssertTrue(bar.waitForExistence(timeout: Self.wait))
        let from = bar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        from.press(forDuration: 0.1, thenDragTo: from.withOffset(CGVector(dx: 0, dy: 700)), withVelocity: .fast, thenHoldForDuration: 0)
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
        XCTAssertFalse(element(app, "accept.send").waitForExistence(timeout: 2))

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
        let send = element(app, "accept.send")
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
        XCTAssertFalse(element(app, "inbox.accept").exists)
        XCTAssertFalse(element(app, "inbox.edit").exists)
        XCTAssertFalse(element(app, "inbox.dismiss").exists)
        again.tap()
        XCTAssertTrue(element(app, "inbox.accept").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(element(app, "inbox.dismiss").exists)
        XCTAssertFalse(element(app, "inbox.again").exists)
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
        XCTAssertFalse(element(app, "inbox.retry").exists)
    }

    /// The UI test runner never answers the permission dialog, so this simulator has not been asked.
    func testTheAlarmScreenSaysAlarmsCannotRingBeforePermissionIsAsked() {
        let app = launch("pairing")
        open(app, section: "alarms")

        XCTAssertTrue(showing(app, "알림을 아직 허용하지 않아").waitForExistence(timeout: Self.wait))
    }
}
